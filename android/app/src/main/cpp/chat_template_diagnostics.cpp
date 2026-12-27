#include "chat_template_diagnostics.h"

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iomanip>
#include <sstream>

namespace llama_android {
namespace {

constexpr size_t kB3600TemplateBufferBytes = 2048;

const char * const kBuiltInTemplates[] = {
    "chatml", "llama2", "mistral", "phi3", "zephyr", "monarch",
    "gemma", "gemma2", "orion", "openchat", "vicuna", "vicuna-orca",
    "deepseek", "command-r", "llama3", "chatglm3", "chatglm4", "minicpm",
    "deepseek2", "exaone3",
};

const char * const kStopMarkers[] = {
    // Include the exact prefixes and literal tags checked by llama_jni.cpp,
    // plus the usual complete tags used by predefined chat templates.
    "<|", "<｜", "<|im_start|>", "<|im_end|>", "<|end|>", "<|EOT|>",
    "<|endoftext|>", "<|end_of_text|>", "<|eot_id|>", "</s>",
    "<end_of_turn>", "[|im_end|]", "<｜end▁of▁sentence｜>",
};

std::string safe_role(const std::string & role) {
    if (role == "system" || role == "user" || role == "assistant" || role == "tool") {
        return role;
    }
    return "unknown";
}

struct RedactedChat {
    std::vector<std::string> roles;
    std::vector<std::string> contents;
    std::vector<llama_chat_message> messages;

    explicit RedactedChat(const std::vector<std::string> & input_roles) {
        roles.reserve(input_roles.size());
        contents.reserve(input_roles.size());
        for (const auto & role : input_roles) {
            const std::string diagnostic_role = safe_role(role);
            roles.push_back(diagnostic_role);
            // These are constants, not copies of any application message.
            contents.push_back("[REDACTED_" + diagnostic_role + "]");
        }
        messages.resize(roles.size());
        for (size_t i = 0; i < roles.size(); ++i) {
            messages[i].role = roles[i].c_str();
            messages[i].content = contents[i].c_str();
        }
    }
};

bool read_metadata(
    llama_model * model,
    const char * key,
    std::string & value,
    int32_t & required_bytes
) {
    required_bytes = llama_model_meta_val_str(model, key, nullptr, 0);
    if (required_bytes < 0) return false;
    std::vector<char> buffer(static_cast<size_t>(required_bytes) + 1, 0);
    const int32_t actual = llama_model_meta_val_str(
        model, key, buffer.data(), buffer.size()
    );
    if (actual < 0) return false;
    const size_t length = std::min(
        static_cast<size_t>(actual), buffer.size() - 1
    );
    value.assign(buffer.data(), length);
    required_bytes = actual;
    return true;
}

bool render_template(
    llama_model * model,
    const char * template_name,
    RedactedChat & chat,
    std::string & output,
    int32_t & result
) {
    if (chat.messages.empty()) {
        result = 0;
        output.clear();
        return true;
    }
    result = llama_chat_apply_template(
        model, template_name, chat.messages.data(), chat.messages.size(),
        true, nullptr, 0
    );
    if (result < 0) {
        output.clear();
        return false;
    }
    std::vector<char> buffer(static_cast<size_t>(result) + 1, 0);
    const int32_t actual = llama_chat_apply_template(
        model, template_name, chat.messages.data(), chat.messages.size(),
        true, buffer.data(), static_cast<int32_t>(buffer.size())
    );
    if (actual < 0) {
        result = actual;
        output.clear();
        return false;
    }
    result = actual;
    const size_t length = std::min(
        static_cast<size_t>(actual), buffer.size() - 1
    );
    output.assign(buffer.data(), length);
    return true;
}

// Diagnostic-only mirror of the existing native post-processing. It does not
// alter the model template or the normal chat-formatting path, and it never
// synthesizes a ChatML fallback.
void apply_native_system_handling(RedactedChat & chat, std::string & prompt) {
    std::string system_placeholder;
    for (size_t i = 0; i < chat.roles.size(); ++i) {
        if (chat.roles[i] == "system") {
            system_placeholder = chat.contents[i];
            break;
        }
    }
    if (system_placeholder.empty() ||
        prompt.find(system_placeholder) != std::string::npos) {
        return;
    }

    const size_t user_chatml = prompt.find("<|im_start|>user");
    const size_t user_deepseek = prompt.find("<｜User｜>");
    if (user_chatml != std::string::npos) {
        prompt.insert(
            user_chatml,
            "<|im_start|>system\n" + system_placeholder + "<|im_end|>\n"
        );
    } else if (user_deepseek != std::string::npos) {
        const size_t insert_at = user_deepseek + std::strlen("<｜User｜>");
        prompt.insert(insert_at, system_placeholder + "\n\n");
    } else {
        prompt = system_placeholder + "\n\n" + prompt;
    }
}

ChatTokenDiagnostic token_diagnostic(
    llama_model * model,
    const std::string & name,
    int32_t id
) {
    ChatTokenDiagnostic diagnostic;
    diagnostic.name = name;
    diagnostic.id = id;
    if (id >= 0 && id < llama_n_vocab(model)) {
        const char * piece = llama_token_get_text(model, id);
        if (piece != nullptr) diagnostic.piece = piece;
        diagnostic.is_eog = llama_token_is_eog(model, id);
    }
    return diagnostic;
}

ChatStopTokenDiagnostic stop_diagnostic(llama_model * model, const char * marker) {
    ChatStopTokenDiagnostic diagnostic;
    diagnostic.marker = marker;
    const std::string text(marker);
    const int32_t first = llama_tokenize(
        model, text.data(), static_cast<int32_t>(text.size()),
        nullptr, 0, false, true
    );
    if (first == 0) {
        // A nonempty marker producing zero tokens is not a successful
        // tokenization. Keep the raw result so the UI cannot mistake an empty
        // ID list for a valid single-token EOG marker.
        diagnostic.error = first;
        return diagnostic;
    }
    const int32_t required = first < 0 ? -first : first;
    if (required <= 0) {
        diagnostic.error = first;
        return diagnostic;
    }
    std::vector<llama_token> ids(static_cast<size_t>(required));
    const int32_t actual = llama_tokenize(
        model, text.data(), static_cast<int32_t>(text.size()),
        ids.data(), required, false, true
    );
    if (actual <= 0) {
        diagnostic.error = actual;
        return diagnostic;
    }
    ids.resize(static_cast<size_t>(actual));
    for (const auto id : ids) diagnostic.ids.push_back(id);
    diagnostic.tokenization_ok = true;
    diagnostic.single_token_eog = ids.size() == 1 &&
                                  llama_token_is_eog(model, ids.front());
    return diagnostic;
}

int32_t metadata_token_id(llama_model * model, const char * key) {
    std::string value;
    int32_t required = -1;
    if (!read_metadata(model, key, value, required) || value.empty()) return -1;
    char * end = nullptr;
    const long parsed = std::strtol(value.c_str(), &end, 10);
    if (end == value.c_str() || end == nullptr || *end != '\0' ||
        parsed < 0 || parsed >= llama_n_vocab(model)) {
        return -1;
    }
    return static_cast<int32_t>(parsed);
}

} // namespace

std::string diagnostic_fnv1a64(const std::string & value) {
    uint64_t hash = 14695981039346656037ULL;
    for (const unsigned char byte : value) {
        hash ^= static_cast<uint64_t>(byte);
        hash *= 1099511628211ULL;
    }
    std::ostringstream output;
    output << std::hex << std::nouppercase << std::setw(16)
           << std::setfill('0') << hash;
    return output.str();
}

std::string diagnostic_escape(const std::string & value) {
    static const char hex[] = "0123456789abcdef";
    std::string output;
    output.reserve(value.size() + 16);
    for (const unsigned char byte : value) {
        switch (byte) {
            case '\\': output += "\\\\"; break;
            case '\n': output += "\\n"; break;
            case '\r': output += "\\r"; break;
            case '\t': output += "\\t"; break;
            default:
                if (byte < 0x20 || byte == 0x7f) {
                    output += "\\x";
                    output.push_back(hex[(byte >> 4) & 0x0f]);
                    output.push_back(hex[byte & 0x0f]);
                } else {
                    output.push_back(static_cast<char>(byte));
                }
        }
    }
    return output;
}

ChatTemplateDiagnostic inspect_chat_template(
    llama_model * model,
    const std::vector<std::string> & roles
) {
    ChatTemplateDiagnostic diagnostic;
    diagnostic.model_loaded = model != nullptr;
    if (model == nullptr) {
        diagnostic.selected_template = "no-model";
        return diagnostic;
    }

    int32_t metadata_bytes = -1;
    diagnostic.template_present = read_metadata(
        model, "tokenizer.chat_template", diagnostic.template_text, metadata_bytes
    );
    diagnostic.template_required_bytes = metadata_bytes;
    diagnostic.truncated_by_b3600_buffer =
        diagnostic.template_present && metadata_bytes >= static_cast<int32_t>(kB3600TemplateBufferBytes);
    if (diagnostic.template_present) {
        diagnostic.template_fnv1a64 = diagnostic_fnv1a64(diagnostic.template_text);
    }

    diagnostic.special_tokens.push_back(token_diagnostic(model, "bos", llama_token_bos(model)));
    diagnostic.special_tokens.push_back(token_diagnostic(model, "eos", llama_token_eos(model)));
    diagnostic.special_tokens.push_back(token_diagnostic(model, "eot", llama_token_eot(model)));
    diagnostic.eom_token_id = metadata_token_id(model, "tokenizer.ggml.eom_token_id");
    if (diagnostic.eom_token_id >= 0) {
        diagnostic.eom_is_eog = llama_token_is_eog(model, diagnostic.eom_token_id);
        diagnostic.special_tokens.push_back(
            token_diagnostic(model, "eom", diagnostic.eom_token_id)
        );
    }
    for (const char * marker : kStopMarkers) {
        diagnostic.stop_tokens.push_back(stop_diagnostic(model, marker));
    }

    RedactedChat chat(roles);
    if (chat.messages.empty()) {
        diagnostic.selected_template = diagnostic.template_present
            ? "metadata-present-not-rendered"
            : "default-chatml-not-rendered";
        return diagnostic;
    }

    const bool rendered = render_template(
        model, nullptr, chat, diagnostic.api_redacted_prompt, diagnostic.api_result
    );
    if (!rendered) {
        // Do not invent a replacement prompt. The caller can see the API error
        // and an unavailable effective-native result instead.
        diagnostic.selected_template = "api-error-no-fallback";
        diagnostic.redacted_prompt.clear();
        diagnostic.effective_native_available = false;
        return diagnostic;
    }

    // b3600 does not expose its selected heuristic branch. This label is an
    // output match against explicit predefined renderers, not direct
    // introspection of the branch chosen inside llama.cpp.
    std::string selected = "unrecognized";
    for (const char * candidate : kBuiltInTemplates) {
        std::string candidate_prompt;
        int32_t candidate_result = -1;
        if (render_template(model, candidate, chat, candidate_prompt, candidate_result) &&
            candidate_prompt == diagnostic.api_redacted_prompt) {
            selected = candidate;
            break;
        }
    }
    diagnostic.selected_template = selected + (
        diagnostic.template_present ? "-metadata-heuristic" : "-default"
    );
    diagnostic.redacted_prompt = diagnostic.api_redacted_prompt;
    apply_native_system_handling(chat, diagnostic.redacted_prompt);
    diagnostic.effective_native_available = true;
    return diagnostic;
}

} // namespace llama_android

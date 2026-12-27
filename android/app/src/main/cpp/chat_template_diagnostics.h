#ifndef LLMNotes_CHAT_TEMPLATE_DIAGNOSTICS_H
#define LLMNotes_CHAT_TEMPLATE_DIAGNOSTICS_H

#include "llama.h"

#include <cstdint>
#include <string>
#include <vector>

namespace llama_android {

struct ChatTokenDiagnostic {
    std::string name;
    int32_t id = -1;
    std::string piece;
    bool is_eog = false;
};

struct ChatStopTokenDiagnostic {
    std::string marker;
    std::vector<int32_t> ids;
    bool single_token_eog = false;
    bool tokenization_ok = false;
    int32_t error = 0;
};

// The input contains roles only. Message contents are deliberately never
// accepted by this interface: diagnostics render fixed placeholders instead.
struct ChatTemplateDiagnostic {
    bool model_loaded = false;
    bool model_vocab_only = false;
    bool inference_run = false;
    bool effective_native_available = false;
    bool template_present = false;
    int32_t template_required_bytes = -1;
    // b3600 reads tokenizer.chat_template through a 2048-byte buffer. This
    // flag tells the caller when that implementation cannot see the full value.
    bool truncated_by_b3600_buffer = false;
    std::string template_fnv1a64;
    std::string template_text;
    std::string selected_template = "no-model";
    int32_t api_result = -1;
    // Raw b3600 llama_chat_apply_template result, before LLMNotes' system
    // message post-processing. Empty when the API returned an error.
    std::string api_redacted_prompt;
    // Diagnostic mirror of the existing native post-processing, with every
    // message content replaced by a fixed placeholder. No ChatML fallback is
    // synthesized here; on API failure this field remains empty.
    std::string redacted_prompt;
    std::vector<ChatTokenDiagnostic> special_tokens;
    std::vector<ChatStopTokenDiagnostic> stop_tokens;
    int32_t eom_token_id = -1;
    bool eom_is_eog = false;
};

ChatTemplateDiagnostic inspect_chat_template(
    llama_model * model,
    const std::vector<std::string> & roles
);

std::string diagnostic_fnv1a64(const std::string & value);
std::string diagnostic_escape(const std::string & value);

} // namespace llama_android

#endif // LLMNotes_CHAT_TEMPLATE_DIAGNOSTICS_H

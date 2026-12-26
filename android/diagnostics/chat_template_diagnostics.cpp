// Host-side chat-template/tokenizer inspection for an exact GGUF.
//
// This command loads only the vocabulary/metadata (vocab_only=true). It does
// not create a context, load weights, or run inference. Message contents in the
// rendered diagnostic are fixed placeholders; no user prompt is read or logged.
//
// Build against the same llama.cpp revision used by the Android app (b3600):
//   g++ -std=c++17 chat_template_diagnostics.cpp \
//     ../app/src/main/cpp/chat_template_diagnostics.cpp \
//     -I../app/src/main/cpp -I$LLAMA_CPP/include -I$LLAMA_CPP/ggml/include \
//     $LLAMA_CPP/libllama.a $LLAMA_CPP/libggml.a -fopenmp -pthread -lm \
//     -o chat_template_diagnostics
//   ./chat_template_diagnostics /path/to/exact-model.gguf
//   ./chat_template_diagnostics /path/to/exact-model.gguf \
//     --official-template /path/to/official-chat-template.jinja

#include "chat_template_diagnostics.h"

#include <fstream>
#include <iomanip>
#include <iostream>
#include <iterator>
#include <string>
#include <vector>

namespace {

void usage(const char * program) {
    std::cerr << "usage:\n"
              << "  " << program << " FILE [--official-template FILE]\n"
              << "FILE is inspected with llama.cpp vocab_only=true; no inference is run.\n"
              << "--official-template expects a raw Jinja template, not tokenizer_config.json.\n";
}

std::string read_file(const std::string & path) {
    std::ifstream input(path, std::ios::binary);
    if (!input) throw std::runtime_error("cannot open " + path);
    return std::string(
        std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()
    );
}

void print_token(const llama_android::ChatTokenDiagnostic & token) {
    std::cout << token.name << "_id=" << token.id << "\n"
              << token.name << "_piece=" << llama_android::diagnostic_escape(token.piece) << "\n"
              << token.name << "_is_eog=" << (token.is_eog ? "true" : "false") << "\n";
}

} // namespace

int main(int argc, char ** argv) {
    if (argc < 2 || argc > 4) {
        usage(argv[0]);
        return 2;
    }
    std::string official_path;
    if (argc == 4) {
        if (std::string(argv[2]) != "--official-template") {
            usage(argv[0]);
            return 2;
        }
        official_path = argv[3];
    } else if (argc == 3) {
        usage(argv[0]);
        return 2;
    }

    llama_backend_init();
    llama_model_params params = llama_model_default_params();
    params.n_gpu_layers = 0;
    params.vocab_only = true;
    params.use_mmap = true;
    params.use_mlock = false;
    params.check_tensors = false;

    llama_model * model = llama_load_model_from_file(argv[1], params);
    if (model == nullptr) {
        std::cerr << "stage=chat-template\nok=false\nerror=llama_load_model_from_file failed\n";
        llama_backend_free();
        return 1;
    }

    try {
        // Roles are fixed and contain no application data. The assistant turn
        // makes history formatting visible as well as the usual system/user turn.
        const std::vector<std::string> roles = {"system", "user", "assistant", "user"};
        const auto diagnostic = llama_android::inspect_chat_template(model, roles);
        char architecture_buffer[128] = {0};
        const int32_t architecture_length = llama_model_meta_val_str(
            model, "general.architecture", architecture_buffer, sizeof(architecture_buffer)
        );
        const std::string architecture = architecture_length >= 0
            ? std::string(architecture_buffer) : "unknown";
        std::cout << "stage=chat-template\n"
                  << "ok=true\n"
                  << "model_vocab_only=true\n"
                  << "inference_run=false\n"
                  << "architecture=" << architecture << "\n"
                  << "template_present=" << (diagnostic.template_present ? "true" : "false") << "\n"
                  << "template_required_bytes=" << diagnostic.template_required_bytes << "\n"
                  << "template_truncated_by_b3600_buffer="
                  << (diagnostic.truncated_by_b3600_buffer ? "true" : "false") << "\n"
                  << "template_fnv1a64=" << diagnostic.template_fnv1a64 << "\n"
                  << "selected_template=" << diagnostic.selected_template << "\n"
                  << "api_result=" << diagnostic.api_result << "\n";

        std::cout << "----- tokenizer.chat_template begin -----\n";
        if (diagnostic.template_present) std::cout << diagnostic.template_text;
        else std::cout << "<missing>";
        std::cout << "\n----- tokenizer.chat_template end -----\n";
        std::cout << "----- api_redacted_prompt begin -----\n"
                  << diagnostic.api_redacted_prompt
                  << "\n----- api_redacted_prompt end -----\n";
        std::cout << "----- redacted_prompt begin -----\n"
                  << diagnostic.redacted_prompt
                  << "\n----- redacted_prompt end -----\n";

        for (const auto & token : diagnostic.special_tokens) print_token(token);
        if (diagnostic.eom_token_id < 0) {
            std::cout << "eom_id=-1\neom_is_eog=false\n";
        } else {
            std::cout << "eom_id=" << diagnostic.eom_token_id << "\n"
                      << "eom_is_eog=" << (diagnostic.eom_is_eog ? "true" : "false") << "\n";
        }
        for (size_t i = 0; i < diagnostic.stop_tokens.size(); ++i) {
            const auto & stop = diagnostic.stop_tokens[i];
            std::cout << "stop_marker[" << i << "]=" << stop.marker << "\n"
                      << "stop_ids[" << i << "]=";
            for (size_t j = 0; j < stop.ids.size(); ++j) {
                if (j != 0) std::cout << ",";
                std::cout << stop.ids[j];
            }
            std::cout << "\nstop_single_token_eog[" << i << "]="
                      << (stop.single_token_eog ? "true" : "false") << "\n"
                      << "stop_tokenization_ok[" << i << "]="
                      << (stop.tokenization_ok ? "true" : "false") << "\n"
                      << "stop_error[" << i << "]=" << stop.error << "\n";
        }

        if (!official_path.empty()) {
            const std::string official = read_file(official_path);
            std::cout << "official_template_match="
                      << (official == diagnostic.template_text ? "true" : "false") << "\n"
                      << "official_template_bytes=" << official.size() << "\n"
                      << "official_template_fnv1a64="
                      << llama_android::diagnostic_fnv1a64(official) << "\n";
        }
    } catch (const std::exception & error) {
        std::cerr << "stage=chat-template\nok=false\nerror=" << error.what() << "\n";
        llama_free_model(model);
        llama_backend_free();
        return 1;
    }

    llama_free_model(model);
    llama_backend_free();
    return 0;
}

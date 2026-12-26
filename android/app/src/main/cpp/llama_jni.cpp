#include <jni.h>
#include <string>
#include <vector>
#include <atomic>
#include <mutex>
#include <algorithm>
#include <cstring>
#include <cerrno>
#include <cstdint>
#include <sys/types.h>
#include <sys/stat.h>
#include <unistd.h>
#include <android/log.h>
#include "llama.h"
#include "chat_template_diagnostics.h"
#include "gguf_preflight.h"
#include "generation_budget.h"

#define TAG "LlamaJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static llama_model   * g_model   = nullptr;
static llama_context * g_context = nullptr;
static std::atomic<bool> g_stop_requested(false);
static std::atomic<bool> g_load_cancel_requested(false);
static std::mutex g_llama_mutex;
// Keeps the count returned by nativeGenerateWithCount tied to its own call,
// even when another generation is requested immediately afterwards.
static std::recursive_mutex g_generation_call_mutex;
static int g_last_generated_count = 0;
static bool g_last_generation_ok = false;
static std::string g_last_error = "";

struct NativeModelResult {
    bool ok = false;
    std::string error_code = "E_UNKNOWN";
    std::string error_message = "Unknown native model error";
    llama_android::GgufInfo info;
    llama_android::MemoryAdmissionResult admission;
    bool model_loaded = false;
    bool mmap_used = false;
    bool mmap_planned = false;
    int context_size = 0;
    int batch_size = 0;
    int requested_context = 0;
    uint64_t available_ram_bytes = 0;
    // Snapshot the published resource count so formatting a returned load
    // result never reads globals after the load mutex has been released.
    int native_resources = 0;
};

static NativeModelResult g_loaded_result;

static std::string json_escape(const std::string & value) {
    static const char hex[] = "0123456789abcdef";
    std::string out;
    out.reserve(value.size() + 2);
    for (unsigned char c : value) {
        switch (c) {
            case '\"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    out += "\\u00";
                    out.push_back(hex[(c >> 4) & 0xF]);
                    out.push_back(hex[c & 0xF]);
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    return out;
}

static std::string json_string(const std::string & value) {
    return "\"" + json_escape(value) + "\"";
}

static std::string native_result_json(const NativeModelResult & result) {
    std::string json = "{";
    json += "\"ok\":" + std::string(result.ok ? "true" : "false");
    json += ",\"errorCode\":" + json_string(result.error_code);
    json += ",\"errorMessage\":" + json_string(result.error_message);
    json += ",\"architecture\":" + json_string(result.info.architecture);
    json += ",\"expertCount\":" + std::to_string(result.info.expert_count);
    json += ",\"topK\":" + std::to_string(result.info.expert_used_count);
    json += ",\"contextSize\":" + std::to_string(result.context_size);
    json += ",\"requestedContextSize\":" + std::to_string(result.requested_context);
    json += ",\"batchSize\":" + std::to_string(result.batch_size);
    json += ",\"memoryEstimateBytes\":" + std::to_string(result.admission.memory_estimate_bytes);
    json += ",\"weightsBytes\":" + std::to_string(result.info.file_size);
    json += ",\"kvCacheBytes\":" + std::to_string(result.admission.kv_cache_bytes);
    json += ",\"availableRamBytes\":" + std::to_string(result.available_ram_bytes);
    json += ",\"mmap\":" + std::string(result.mmap_used ? "true" : "false");
    json += ",\"mmapPlanned\":" + std::string(result.mmap_planned ? "true" : "false");
    json += ",\"modelLoaded\":" + std::string(result.model_loaded ? "true" : "false");
    json += ",\"nativeResources\":" + std::to_string(result.native_resources);
    json += "}";
    return json;
}

static std::string chat_diagnostics_json(const llama_android::ChatTemplateDiagnostic & diagnostic) {
    std::string json = "{";
    json += "\"ok\":true";
    json += ",\"modelLoaded\":" + std::string(diagnostic.model_loaded ? "true" : "false");
    json += ",\"modelVocabOnly\":" + std::string(diagnostic.model_vocab_only ? "true" : "false");
    json += ",\"inferenceRun\":" + std::string(diagnostic.inference_run ? "true" : "false");
    json += ",\"effectiveNativeAvailable\":" +
            std::string(diagnostic.effective_native_available ? "true" : "false");
    json += ",\"templatePresent\":" + std::string(diagnostic.template_present ? "true" : "false");
    json += ",\"templateRequiredBytes\":" + std::to_string(diagnostic.template_required_bytes);
    json += ",\"truncatedByB3600Buffer\":" +
            std::string(diagnostic.truncated_by_b3600_buffer ? "true" : "false");
    json += ",\"templateFnv1a64\":" + json_string(diagnostic.template_fnv1a64);
    // This is model-provided metadata, not an application message. It lets the
    // exact GGUF template be compared with the official tokenizer template.
    json += ",\"templateText\":" + json_string(diagnostic.template_text);
    json += ",\"selectedTemplate\":" + json_string(diagnostic.selected_template);
    json += ",\"apiResult\":" + std::to_string(diagnostic.api_result);
    json += ",\"apiRedactedPrompt\":" + json_string(diagnostic.api_redacted_prompt);
    json += ",\"redactedPrompt\":" + json_string(diagnostic.redacted_prompt);

    json += ",\"specialTokens\":[";
    for (size_t i = 0; i < diagnostic.special_tokens.size(); ++i) {
        if (i != 0) json += ",";
        const auto & token = diagnostic.special_tokens[i];
        json += "{\"name\":" + json_string(token.name);
        json += ",\"id\":" + std::to_string(token.id);
        json += ",\"isEog\":" + std::string(token.is_eog ? "true" : "false") + "}";
    }
    json += "]";

    json += ",\"stopTokens\":[";
    for (size_t i = 0; i < diagnostic.stop_tokens.size(); ++i) {
        if (i != 0) json += ",";
        const auto & stop = diagnostic.stop_tokens[i];
        json += "{\"marker\":" + json_string(stop.marker) + ",\"ids\":[";
        for (size_t j = 0; j < stop.ids.size(); ++j) {
            if (j != 0) json += ",";
            json += std::to_string(stop.ids[j]);
        }
        json += "],\"singleTokenEog\":" +
                std::string(stop.single_token_eog ? "true" : "false");
        json += ",\"tokenizationOk\":" +
                std::string(stop.tokenization_ok ? "true" : "false");
        json += ",\"error\":" + std::to_string(stop.error) + "}";
    }
    json += "]";
    json += ",\"eomTokenId\":" + std::to_string(diagnostic.eom_token_id);
    json += ",\"eomIsEog\":" + std::string(diagnostic.eom_is_eog ? "true" : "false");
    json += "}";
    return json;
}

static NativeModelResult native_error(
    const std::string & code,
    const std::string & message,
    int requested_context = 0,
    uint64_t available_ram_bytes = 0
) {
    NativeModelResult result;
    result.ok = false;
    result.error_code = code;
    result.error_message = message;
    result.requested_context = requested_context;
    result.available_ram_bytes = available_ram_bytes;
    return result;
}

static void free_global_model() {
    if (g_context) {
        llama_free(g_context);
        g_context = nullptr;
    }
    if (g_model) {
        llama_free_model(g_model);
        g_model = nullptr;
    }
    g_loaded_result = NativeModelResult();
}

static bool load_progress_callback(float progress, void * user_data) {
    (void) progress;
    auto * stop_requested = static_cast<std::atomic<bool> *>(user_data);
    return stop_requested == nullptr || !stop_requested->load(std::memory_order_relaxed);
}

static NativeModelResult inspect_model_result(
    const std::string & path,
    int requested_context,
    uint64_t available_ram_bytes,
    const std::atomic<bool> * cancel_requested
) {
    NativeModelResult result = native_error("E_GGUF_INVALID", "GGUF inspection failed",
                                             requested_context, available_ram_bytes);
    auto preflight = llama_android::inspect_gguf(path, cancel_requested);
    result.info = std::move(preflight.info);
    if (!preflight.ok) {
        result.error_code = preflight.error_code;
        result.error_message = preflight.error_message;
        return result;
    }

    result.ok = true;
    result.error_code = "NONE";
    result.error_message.clear();
    if (result.info.architecture != "qwen2moe") {
        // Existing dense models retain their legacy loader path.
        return result;
    }

    std::string validation_code;
    std::string validation_message;
    if (!llama_android::validate_qwen2moe(result.info, validation_code, validation_message)) {
        result.ok = false;
        result.error_code = validation_code;
        result.error_message = validation_message;
        return result;
    }

    result.admission = llama_android::admit_qwen2moe_memory(
        result.info, requested_context, available_ram_bytes
    );
    result.available_ram_bytes = result.admission.available_ram_bytes;
    result.context_size = result.admission.context_size;
    result.batch_size = result.admission.batch_size;
    result.mmap_planned = true; // MoE never retries with use_mmap=false
    result.mmap_used = false;   // becomes true only after the model is actually loaded
    if (!result.admission.ok) {
        result.ok = false;
        result.error_code = result.admission.error_code;
        result.error_message = result.admission.error_message;
    }
    return result;
}

static void llama_log_callback_capture(enum ggml_log_level level, const char * text, void * user_data) {
    (void) user_data;
    if (text) {
        if (level == GGML_LOG_LEVEL_ERROR) {
            LOGE("%s", text);
            g_last_error += text;
        } else if (level == GGML_LOG_LEVEL_WARN) {
            LOGE("%s", text);
        } else {
            LOGI("%s", text);
        }
    }
}

// The inspector renders fixed placeholders, so neither user nor system message
// text can reach logcat through this function.
static void log_chat_template_diagnostic(
    const llama_android::ChatTemplateDiagnostic & diagnostic,
    bool include_prompt
) {
    if (!include_prompt) {
        const std::string fingerprint = diagnostic.template_fnv1a64.empty()
            ? "none" : diagnostic.template_fnv1a64;
        LOGI(
            "GGUF_CHAT template_present=%d template_bytes=%d truncated_by_b3600=%d fnv1a64=%s",
            diagnostic.template_present ? 1 : 0,
            diagnostic.template_required_bytes,
            diagnostic.truncated_by_b3600_buffer ? 1 : 0,
            fingerprint.c_str()
        );
        for (const auto & token : diagnostic.special_tokens) {
            LOGI(
                "GGUF_STOP %s id=%d eog=%d",
                token.name.c_str(), token.id, token.is_eog ? 1 : 0
            );
        }
        for (size_t i = 0; i < diagnostic.stop_tokens.size(); ++i) {
            const auto & stop = diagnostic.stop_tokens[i];
            std::string ids;
            for (size_t j = 0; j < stop.ids.size(); ++j) {
                if (j != 0) ids += ",";
                ids += std::to_string(stop.ids[j]);
            }
            LOGI(
                "GGUF_STOP marker=%s ids=%s single_token_eog=%d tokenization_ok=%d error=%d",
                stop.marker.c_str(), ids.c_str(),
                stop.single_token_eog ? 1 : 0, stop.tokenization_ok ? 1 : 0, stop.error
            );
        }
        return;
    }

    LOGI(
        "GGUF_CHAT selected=%s api_result=%d template_present=%d truncated_by_b3600=%d",
        diagnostic.selected_template.c_str(), diagnostic.api_result,
        diagnostic.template_present ? 1 : 0,
        diagnostic.truncated_by_b3600_buffer ? 1 : 0
    );
    std::string api_prompt = llama_android::diagnostic_escape(diagnostic.api_redacted_prompt);
    const bool api_truncated = api_prompt.size() > 3500;
    if (api_truncated) api_prompt.resize(3500);
    LOGI("GGUF_API_PROMPT redacted=%s truncated=%d", api_prompt.c_str(), api_truncated ? 1 : 0);
    std::string prompt = llama_android::diagnostic_escape(diagnostic.redacted_prompt);
    const bool truncated = prompt.size() > 3500;
    if (truncated) prompt.resize(3500);
    LOGI("GGUF_PROMPT redacted=%s truncated=%d", prompt.c_str(), truncated ? 1 : 0);
}

/**
 * Безопасное преобразование стандартной UTF-8 строки (включая 4-байтные эмодзи)
 * в JNI jstring через UTF-16 (env->NewString), избегая крашей ART в NewStringUTF.
 */
static jstring utf8_to_jstring(JNIEnv *env, const std::string &utf8) {
    std::vector<jchar> utf16;
    utf16.reserve(utf8.size());

    size_t i = 0;
    const size_t n = utf8.size();
    while (i < n) {
        uint8_t c = static_cast<uint8_t>(utf8[i]);
        uint32_t cp = 0;
        size_t extra = 0;

        if (c < 0x80) {
            cp = c;
            extra = 0;
        } else if ((c & 0xE0) == 0xC0) {
            cp = c & 0x1F;
            extra = 1;
        } else if ((c & 0xF0) == 0xE0) {
            cp = c & 0x0F;
            extra = 2;
        } else if ((c & 0xF8) == 0xF0) {
            cp = c & 0x07;
            extra = 3;
        } else {
            // Невалидный байт — заменяем на U+FFFD
            utf16.push_back(0xFFFD);
            i++;
            continue;
        }

        if (i + extra >= n) {
            utf16.push_back(0xFFFD);
            break;
        }

        bool valid = true;
        for (size_t k = 1; k <= extra; ++k) {
            uint8_t cc = static_cast<uint8_t>(utf8[i + k]);
            if ((cc & 0xC0) != 0x80) {
                valid = false;
                break;
            }
            cp = (cp << 6) | (cc & 0x3F);
        }

        if (!valid) {
            utf16.push_back(0xFFFD);
            i++;
            continue;
        }

        i += extra + 1;

        if (cp <= 0xFFFF) {
            utf16.push_back(static_cast<jchar>(cp));
        } else if (cp <= 0x10FFFF) {
            cp -= 0x10000;
            utf16.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        } else {
            utf16.push_back(0xFFFD);
        }
    }

    return env->NewString(utf16.empty() ? nullptr : utf16.data(), static_cast<jsize>(utf16.size()));
}

/**
 * Безопасное преобразование JNI jstring (UTF-16) в стандартную UTF-8 строку (включая 4-байтные эмодзи).
 */
static std::string jstring_to_utf8(JNIEnv *env, jstring jstr) {
    if (!jstr) return "";
    const jchar *chars = env->GetStringChars(jstr, nullptr);
    if (!chars) return "";
    jsize len = env->GetStringLength(jstr);

    std::string out;
    out.reserve(static_cast<size_t>(len) * 2);

    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && (i + 1) < len) {
            uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                cp = 0x10000 + (((cp - 0xD800) << 10) | (low - 0xDC00));
                i++;
            }
        }
        if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }

    env->ReleaseStringChars(jstr, chars);
    return out;
}

/**
 * Вычисляет длину завершённого валидного UTF-8 префикса строки, оставляя неполную
 * многобайтовую последовательность в хвосте для следующего токена.
 */
static size_t valid_utf8_prefix_len(const std::string &s) {
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        uint8_t c = static_cast<uint8_t>(s[i]);
        size_t need = 1;
        if (c < 0x80) {
            need = 1;
        } else if ((c & 0xE0) == 0xC0) {
            need = 2;
        } else if ((c & 0xF0) == 0xE0) {
            need = 3;
        } else if ((c & 0xF8) == 0xF0) {
            need = 4;
        } else {
            // Одиночный невалидный continuation-байт — пропускаем
            i++;
            continue;
        }
        if (i + need > n) {
            break; // Незавершённая последовательность в конце — ждём следующий токен
        }
        i += need;
    }
    return i;
}

static bool ends_with(const std::string &str, const std::string &suffix) {
    return str.size() >= suffix.size() &&
           str.compare(str.size() - suffix.size(), suffix.size(), suffix) == 0;
}

static void batch_add_token(struct llama_batch & batch, llama_token id, llama_pos pos, const std::vector<llama_seq_id> & seq_ids, bool logits) {
    batch.token   [batch.n_tokens] = id;
    batch.pos     [batch.n_tokens] = pos;
    batch.n_seq_id[batch.n_tokens] = static_cast<int32_t>(seq_ids.size());
    for (size_t i = 0; i < seq_ids.size(); ++i) {
        batch.seq_id[batch.n_tokens][i] = seq_ids[i];
    }
    batch.logits  [batch.n_tokens] = logits;
    batch.n_tokens++;
}

static NativeModelResult load_model_with_capabilities(
    JNIEnv * env,
    jstring model_path,
    jint n_ctx,
    jint n_threads,
    jlong available_ram_bytes
) {
    // Stop the previous generation/load before waiting for the native mutex.
    // The progress callback observes g_load_cancel_requested during weight I/O.
    g_stop_requested.store(true);
    g_load_cancel_requested.store(true);
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    g_stop_requested.store(false);
    g_load_cancel_requested.store(false);
    g_last_error.clear();
    free_global_model();

    NativeModelResult result = native_error("E_GGUF_INVALID", "GGUF inspection failed", n_ctx);
    std::string path = jstring_to_utf8(env, model_path);
    if (path.empty()) {
        result.error_code = "E_GGUF_OPEN";
        result.error_message = "Не удалось прочитать путь к файлу модели";
        return result;
    }

    const uint64_t available_ram = available_ram_bytes > 0
        ? static_cast<uint64_t>(available_ram_bytes) : 0;
    result = inspect_model_result(path, n_ctx, available_ram, &g_load_cancel_requested);
    if (!result.ok) return result;

    const bool is_qwen2moe = result.info.architecture == "qwen2moe";
    if (is_qwen2moe && !llama_supports_mmap()) {
        // b3600 silently disables mmap on unsupported platforms. Refuse that
        // fallback for large MoE instead of allowing an unmapped RAM copy.
        result.ok = false;
        result.error_code = "E_MMAP_UNSUPPORTED";
        result.error_message = "qwen2moe requires mmap on this device";
        return result;
    }
    // Keep the legacy dense-file size guard. MoE admission uses the real file
    // size and never treats a small/empty file as a valid model.
    if (!is_qwen2moe && result.info.file_size < 1024 * 1024) {
        result.ok = false;
        result.error_code = "E_GGUF_INVALID";
        result.error_message = "Файл поврежден или недокачан";
        return result;
    }

    // Tensor descriptors are needed only for validation/admission. Do not retain
    // a potentially large map in the process-wide last-load status.
    result.info.tensors.clear();
    result.info.tensors.rehash(0);

    llama_model_params model_params = llama_model_default_params();
    model_params.n_gpu_layers = 0; // CPU is the only backend in this MVP
    model_params.use_mmap = true;
    model_params.use_mlock = false;
    model_params.check_tensors = false;
    model_params.progress_callback = load_progress_callback;
    model_params.progress_callback_user_data = &g_load_cancel_requested;

    auto load_weights = [&](bool use_mmap) -> llama_model * {
        g_last_error.clear();
        model_params.use_mmap = use_mmap;
        return llama_load_model_from_file(path.c_str(), model_params);
    };

    llama_model * new_model = load_weights(true);
    bool used_mmap = true;
    if (new_model == nullptr && !is_qwen2moe && !g_load_cancel_requested.load()) {
        // Preserve the historical dense fallback. It is deliberately unreachable
        // for qwen2moe, where an unmapped copy can exhaust large-MoE RAM.
        used_mmap = false;
        new_model = load_weights(false);
    }

    if (new_model == nullptr) {
        if (g_load_cancel_requested.load()) {
            result.ok = false;
            result.error_code = "E_CANCELLED";
            result.error_message = "Загрузка модели отменена";
        } else {
            result.ok = false;
            result.error_code = "E_MODEL_LOAD";
            result.error_message = "Ошибка llama_load_model_from_file: " +
                (g_last_error.empty() ? std::string("неверный формат GGUF или поврежденный файл") : g_last_error);
        }
        return result;
    }
    if (g_load_cancel_requested.load()) {
        llama_free_model(new_model);
        result.ok = false;
        result.error_code = "E_CANCELLED";
        result.error_message = "Загрузка модели отменена";
        return result;
    }

    struct ContextAttempt {
        int context_size;
        llama_android::MemoryAdmissionResult admission;
    };
    std::vector<ContextAttempt> context_attempts;
    const int requested_context = n_ctx > 0 ? n_ctx : 4096;

    if (is_qwen2moe) {
        // Admission has already rejected every larger context. If context
        // allocation still fails, only try smaller contexts that independently
        // pass admission; never weaken mmap or metadata validation.
        bool selected_seen = false;
        for (int candidate : result.admission.context_candidates) {
            if (!selected_seen) {
                if (candidate != result.admission.context_size) continue;
                selected_seen = true;
            }
            auto admission = llama_android::admit_qwen2moe_memory(
                result.info, candidate, available_ram
            );
            if (!admission.ok || admission.context_size <= 0) continue;
            context_attempts.push_back({admission.context_size, std::move(admission)});
        }
        if (context_attempts.empty()) {
            llama_free_model(new_model);
            result.ok = false;
            result.error_code = "E_MEMORY_INSUFFICIENT";
            result.error_message = "Нет контекста, прошедшего проверку памяти";
            return result;
        }
    } else {
        // Legacy dense context fallback: 4096 -> 2048 -> 1024 -> 512.
        context_attempts.push_back({requested_context, {}});
        for (int fallback : {2048, 1024, 512}) {
            if (fallback < requested_context) {
                context_attempts.push_back({fallback, {}});
            }
        }
    }

    llama_context * new_context = nullptr;
    llama_android::MemoryAdmissionResult actual_admission;
    for (const auto & attempt : context_attempts) {
        if (g_load_cancel_requested.load()) {
            llama_free_model(new_model);
            result.ok = false;
            result.error_code = "E_CANCELLED";
            result.error_message = "Загрузка модели отменена";
            return result;
        }

        llama_context_params ctx_params = llama_context_default_params();
        ctx_params.n_ctx = static_cast<uint32_t>(attempt.context_size);
        if (is_qwen2moe) {
            ctx_params.n_batch = static_cast<uint32_t>(attempt.admission.batch_size);
            ctx_params.n_ubatch = std::min<uint32_t>(512, ctx_params.n_batch);
            // Keep the allocation assumptions in admit_qwen2moe_memory()
            // explicit: default b3600 CPU K/V are F16 and flash attention is off.
            ctx_params.type_k = GGML_TYPE_F16;
            ctx_params.type_v = GGML_TYPE_F16;
            ctx_params.flash_attn = false;
        } else {
            ctx_params.n_batch = 512;
        }
        ctx_params.n_threads = n_threads > 0 ? n_threads : 2;
        ctx_params.n_threads_batch = n_threads > 0 ? n_threads : 2;

        new_context = llama_new_context_with_model(new_model, ctx_params);
        if (new_context != nullptr) {
            actual_admission = attempt.admission;
            break;
        }
    }

    if (new_context == nullptr) {
        llama_free_model(new_model);
        result.ok = false;
        result.error_code = g_load_cancel_requested.load() ? "E_CANCELLED" : "E_CONTEXT_CREATE";
        result.error_message = g_load_cancel_requested.load()
            ? "Загрузка модели отменена"
            : "Недостаточно памяти для создания контекста: " + g_last_error;
        return result;
    }
    if (g_load_cancel_requested.load()) {
        llama_free(new_context);
        llama_free_model(new_model);
        result.ok = false;
        result.error_code = "E_CANCELLED";
        result.error_message = "Загрузка модели отменена";
        return result;
    }

    if (is_qwen2moe) result.admission = std::move(actual_admission);
    result.model_loaded = true;
    result.mmap_used = used_mmap;
    result.mmap_planned = true;
    result.context_size = static_cast<int>(llama_n_ctx(new_context));
    result.batch_size = static_cast<int>(llama_n_batch(new_context));
    result.ok = true;
    result.error_code = "NONE";
    result.error_message.clear();

    // Publish only a complete model + context pair. All other JNI operations
    // hold g_llama_mutex, so they cannot observe a half-initialized pair.
    g_model = new_model;
    g_context = new_context;
    result.native_resources = 2;
    g_loaded_result = result;
    return result;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeInit(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    LOGI("Инициализация llama_backend_init()");
    llama_backend_init();
    llama_log_set(llama_log_callback_capture, nullptr);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeLoadModel(
    JNIEnv *env,
    jobject thiz,
    jstring model_path,
    jint n_ctx,
    jint n_threads
) {
    (void) thiz;
    // Compatibility wrapper for existing callers. New Kotlin code uses the
    // structured API below so it can receive the selected context and MoE metadata.
    NativeModelResult result = load_model_with_capabilities(
        env, model_path, n_ctx, n_threads, 0
    );
    return utf8_to_jstring(env, result.ok ? "" : result.error_message);
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativePreflightModel(
    JNIEnv *env,
    jobject thiz,
    jstring model_path,
    jint n_ctx,
    jlong available_ram_bytes
) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    const uint64_t available_ram = available_ram_bytes > 0
        ? static_cast<uint64_t>(available_ram_bytes) : 0;
    const std::string path = jstring_to_utf8(env, model_path);
    NativeModelResult result = native_error(
        "E_GGUF_INVALID", "GGUF inspection failed", n_ctx, available_ram
    );
    if (path.empty()) {
        result.error_code = "E_GGUF_OPEN";
        result.error_message = "Не удалось прочитать путь к файлу модели";
    } else {
        std::atomic<bool> cancel_requested(false);
        result = inspect_model_result(path, n_ctx, available_ram, &cancel_requested);
    }
    result.native_resources = (g_model != nullptr ? 1 : 0) + (g_context != nullptr ? 1 : 0);
    return utf8_to_jstring(env, native_result_json(result));
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeLoadModelWithCapabilities(
    JNIEnv *env,
    jobject thiz,
    jstring model_path,
    jint n_ctx,
    jint n_threads,
    jlong available_ram_bytes
) {
    (void) thiz;
    NativeModelResult result = load_model_with_capabilities(
        env, model_path, n_ctx, n_threads, available_ram_bytes
    );
    return utf8_to_jstring(env, native_result_json(result));
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeGetModelStatus(JNIEnv *env, jobject thiz) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    NativeModelResult result = g_loaded_result;
    result.native_resources = (g_model != nullptr ? 1 : 0) + (g_context != nullptr ? 1 : 0);
    result.model_loaded = g_model != nullptr && g_context != nullptr;
    result.ok = result.model_loaded;
    if (!result.model_loaded) {
        result.error_code = "E_MODEL_NOT_LOADED";
        result.error_message = "Модель не загружена";
    } else {
        result.error_code = "NONE";
        result.error_message.clear();
        result.context_size = static_cast<int>(llama_n_ctx(g_context));
        result.batch_size = static_cast<int>(llama_n_batch(g_context));
    }
    return utf8_to_jstring(env, native_result_json(result));
}

JNIEXPORT jint JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeGetNativeResourceCount(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    return static_cast<jint>((g_model != nullptr ? 1 : 0) + (g_context != nullptr ? 1 : 0));
}

JNIEXPORT void JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeStop(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    LOGI("Запрос на прерывание инференса или загрузки");
    g_stop_requested.store(true);
    g_load_cancel_requested.store(true);
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeInspectChatTemplate(
    JNIEnv *env,
    jobject thiz,
    jstring model_path
) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    const std::string path = jstring_to_utf8(env, model_path);
    if (path.empty()) {
        return utf8_to_jstring(env, "{\"ok\":false,\"errorCode\":\"E_GGUF_OPEN\",\"inferenceRun\":false}");
    }

    // SAF supplies /proc/self/fd/<fd>. Keep the descriptor open in Kotlin and
    // load only metadata/vocabulary here. No context, weights decode, or
    // inference is created, and the path itself is never returned in JSON.
    llama_backend_init();
    llama_model_params params = llama_model_default_params();
    params.n_gpu_layers = 0;
    params.vocab_only = true;
    params.use_mmap = false;
    params.use_mlock = false;
    params.check_tensors = false;
    llama_model * model = llama_load_model_from_file(path.c_str(), params);
    if (model == nullptr) {
        return utf8_to_jstring(env, "{\"ok\":false,\"errorCode\":\"E_MODEL_LOAD\",\"inferenceRun\":false}");
    }

    std::string json;
    try {
        // Only fixed role names are supplied. Message contents are constants
        // inside the inspector, so no application user text can enter JSON.
        const std::vector<std::string> roles = {"system", "user", "assistant", "user"};
        auto diagnostic = llama_android::inspect_chat_template(model, roles);
        diagnostic.model_vocab_only = true;
        diagnostic.inference_run = false;
        log_chat_template_diagnostic(diagnostic, true);
        json = chat_diagnostics_json(diagnostic);
    } catch (...) {
        llama_free_model(model);
        return utf8_to_jstring(env, "{\"ok\":false,\"errorCode\":\"E_INSPECTION\",\"inferenceRun\":false}");
    }
    llama_free_model(model);
    return utf8_to_jstring(env, json);
}

JNIEXPORT void JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeUnload(JNIEnv *env, jobject thiz) {
    (void) env;
    (void) thiz;
    LOGI("Выгрузка модели и освобождение памяти");
    g_stop_requested.store(true);
    g_load_cancel_requested.store(true);
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    free_global_model();
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeFormatPrompt(
    JNIEnv *env,
    jobject thiz,
    jstring system_prompt_str,
    jstring user_prompt_str
) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    if (!g_model) return user_prompt_str ? user_prompt_str : utf8_to_jstring(env, "");

    std::string sys_str = jstring_to_utf8(env, system_prompt_str);
    std::string usr_str = jstring_to_utf8(env, user_prompt_str);

    std::vector<llama_chat_message> chat;
    if (!sys_str.empty()) {
        chat.push_back({"system", sys_str.c_str()});
    }
    if (!usr_str.empty()) {
        chat.push_back({"user", usr_str.c_str()});
    }

    if (chat.empty()) {
        return utf8_to_jstring(env, "");
    }

    int32_t req_len = llama_chat_apply_template(g_model, nullptr, chat.data(), chat.size(), true, nullptr, 0);
    if (req_len > 0) {
        std::vector<char> buf(req_len + 1, 0);
        int32_t res_len = llama_chat_apply_template(g_model, nullptr, chat.data(), chat.size(), true, buf.data(), buf.size());
        if (res_len > 0) {
            std::string templated(buf.data(), res_len);

            // Если шаблон опустил system prompt (как в DeepSeek-R1 / Gemma):
            if (!sys_str.empty() && templated.find(sys_str) == std::string::npos) {
                LOGI("Шаблон модели опустил system prompt. Внедряем системную инструкцию.");
                size_t user_chatml = templated.find("<|im_start|>user");
                size_t user_deepseek = templated.find("<｜User｜>");
                if (user_chatml != std::string::npos) {
                    templated.insert(user_chatml, "<|im_start|>system\n" + sys_str + "<|im_end|>\n");
                } else if (user_deepseek != std::string::npos) {
                    size_t insert_pos = user_deepseek + strlen("<｜User｜>");
                    templated.insert(insert_pos, sys_str + "\n\n");
                } else {
                    templated = sys_str + "\n\n" + templated;
                }
            }

            return utf8_to_jstring(env, templated);
        }
    }

    std::string fallback = "";
    if (!sys_str.empty()) {
        fallback += "<|im_start|>system\n" + sys_str + "<|im_end|>\n";
    }
    fallback += "<|im_start|>user\n" + usr_str + "<|im_end|>\n<|im_start|>assistant\n";

    return utf8_to_jstring(env, fallback);
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeFormatChat(
    JNIEnv *env,
    jobject thiz,
    jobjectArray roles_arr,
    jobjectArray contents_arr
) {
    (void) thiz;
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    if (!roles_arr || !contents_arr) {
        return utf8_to_jstring(env, "");
    }

    int n_msgs = std::min(env->GetArrayLength(roles_arr), env->GetArrayLength(contents_arr));
    if (n_msgs <= 0) {
        return utf8_to_jstring(env, "");
    }

    std::vector<std::string> roles(n_msgs);
    std::vector<std::string> contents(n_msgs);
    std::vector<llama_chat_message> chat(n_msgs);
    std::string sys_content = "";

    for (int i = 0; i < n_msgs; i++) {
        jstring r_str = (jstring)env->GetObjectArrayElement(roles_arr, i);
        jstring c_str = (jstring)env->GetObjectArrayElement(contents_arr, i);

        roles[i] = jstring_to_utf8(env, r_str);
        contents[i] = jstring_to_utf8(env, c_str);

        if (roles[i] == "system" && sys_content.empty()) {
            sys_content = contents[i];
        }

        if (r_str) env->DeleteLocalRef(r_str);
        if (c_str) env->DeleteLocalRef(c_str);

        chat[i].role = roles[i].c_str();
        chat[i].content = contents[i].c_str();
    }

    if (g_model) {
        int32_t req_len = llama_chat_apply_template(g_model, nullptr, chat.data(), chat.size(), true, nullptr, 0);
        if (req_len > 0) {
            std::vector<char> buf(req_len + 1, 0);
            int32_t res_len = llama_chat_apply_template(g_model, nullptr, chat.data(), chat.size(), true, buf.data(), buf.size());
            if (res_len > 0) {
                std::string templated(buf.data(), res_len);

                // Если шаблон опустил system prompt (как в DeepSeek-R1 / Gemma):
                if (!sys_content.empty() && templated.find(sys_content) == std::string::npos) {
                    LOGI("Шаблон модели опустил system prompt. Внедряем системную инструкцию.");
                    size_t user_chatml = templated.find("<|im_start|>user");
                    size_t user_deepseek = templated.find("<｜User｜>");
                    if (user_chatml != std::string::npos) {
                        templated.insert(user_chatml, "<|im_start|>system\n" + sys_content + "<|im_end|>\n");
                    } else if (user_deepseek != std::string::npos) {
                        size_t insert_pos = user_deepseek + strlen("<｜User｜>");
                        templated.insert(insert_pos, sys_content + "\n\n");
                    } else {
                        templated = sys_content + "\n\n" + templated;
                    }
                }

                return utf8_to_jstring(env, templated);
            }
        }
    }

    // Резервный формат ChatML при отсутствии шаблона в метаданных модели
    std::string fallback = "";
    for (int i = 0; i < n_msgs; i++) {
        fallback += "<|im_start|>" + roles[i] + "\n" + contents[i] + "<|im_end|>\n";
    }
    fallback += "<|im_start|>assistant\n";

    return utf8_to_jstring(env, fallback);
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeGenerate(
    JNIEnv *env,
    jobject thiz,
    jstring prompt_str,
    jint max_tokens,
    jfloat temperature,
    jfloat top_p,
    jobject callback_obj
) {
    (void) thiz;
    std::lock_guard<std::recursive_mutex> call_lock(g_generation_call_mutex);
    std::lock_guard<std::mutex> lock(g_llama_mutex);
    g_last_generated_count = 0;
    g_last_generation_ok = false;
    if (!g_model || !g_context) {
        LOGE("Модель не инициализирована!");
        return utf8_to_jstring(env, "Ошибка: модель не загружена.");
    }

    std::string prompt = jstring_to_utf8(env, prompt_str);
    if (prompt.empty()) {
        g_last_generation_ok = true;
        return utf8_to_jstring(env, "");
    }

    g_stop_requested.store(false);

    jclass callback_class = nullptr;
    jmethodID on_token_method = nullptr;
    if (callback_obj != nullptr) {
        callback_class = env->GetObjectClass(callback_obj);
        on_token_method = env->GetMethodID(callback_class, "onToken", "(Ljava/lang/String;)V");
    }

    // Токенизация входного промпта (add_special = false, чтобы не дублировать BOS)
    int n_prompt_tokens = -llama_tokenize(g_model, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, false, true);
    if (n_prompt_tokens <= 0) {
        if (callback_class) env->DeleteLocalRef(callback_class);
        return utf8_to_jstring(env, "Ошибка токенизации");
    }

    std::vector<llama_token> prompt_tokens(n_prompt_tokens);
    if (llama_tokenize(g_model, prompt.c_str(), static_cast<int32_t>(prompt.size()), prompt_tokens.data(), static_cast<int32_t>(prompt_tokens.size()), false, true) < 0) {
        if (callback_class) env->DeleteLocalRef(callback_class);
        return utf8_to_jstring(env, "Ошибка токенизации");
    }

    // Защита от переполнения контекстного окна n_ctx
    const int n_ctx = static_cast<int>(llama_n_ctx(g_context));
    const int max_prompt_tokens = std::max(64, n_ctx - 32);
    if (static_cast<int>(prompt_tokens.size()) > max_prompt_tokens) {
        LOGI("Промпт (%zu токенов) превышает лимит контекста (%d). Обрезаем старую часть.", prompt_tokens.size(), max_prompt_tokens);
        // Сохраняем BOS/начало (64 токена) и самый свежий хвост
        std::vector<llama_token> trimmed;
        trimmed.reserve(max_prompt_tokens);
        int keep_head = std::min(64, max_prompt_tokens / 4);
        int keep_tail = max_prompt_tokens - keep_head;
        trimmed.insert(trimmed.end(), prompt_tokens.begin(), prompt_tokens.begin() + keep_head);
        trimmed.insert(trimmed.end(), prompt_tokens.end() - keep_tail, prompt_tokens.end());
        prompt_tokens.swap(trimmed);
    }

    // Подготовка KV-кэша и батчевое декодирование промпта по 512 токенов (исправляет SIGSEGV при длинном контексте!)
    llama_kv_cache_clear(g_context);
    const int n_batch = 512;
    struct llama_batch batch = llama_batch_init(n_batch, 0, 1);

    for (size_t start = 0; start < prompt_tokens.size(); start += n_batch) {
        if (g_stop_requested.load()) {
            llama_batch_free(batch);
            if (callback_class) env->DeleteLocalRef(callback_class);
            g_last_generation_ok = true;
            return utf8_to_jstring(env, "");
        }
        batch.n_tokens = 0;
        size_t end = std::min(prompt_tokens.size(), start + static_cast<size_t>(n_batch));
        for (size_t i = start; i < end; ++i) {
            bool need_logits = (i == prompt_tokens.size() - 1);
            batch_add_token(batch, prompt_tokens[i], static_cast<llama_pos>(i), { 0 }, need_logits);
        }
        if (llama_decode(g_context, batch) != 0) {
            LOGE("Ошибка: сбой llama_decode для чанка промпта [%zu..%zu)", start, end);
            llama_batch_free(batch);
            if (callback_class) env->DeleteLocalRef(callback_class);
            return utf8_to_jstring(env, "Ошибка декодирования промпта");
        }
    }

    std::string full_response = "";
    std::string utf8_pending = "";
    int n_cur = static_cast<int>(prompt_tokens.size());
    int generated_count = 0;
    int32_t n_vocab = llama_n_vocab(g_model);

    std::vector<llama_token> last_tokens;
    last_tokens.reserve(64);

    // Reuse sampling storage between tokens: allocating a full vocabulary vector on every
    // decode step caused severe allocator overhead on Android CPUs.
    std::vector<llama_token_data> candidates;
    candidates.reserve(n_vocab);

    // Цикл декодирования токенов (с защитой n_cur < n_ctx)
    while (generated_count < max_tokens && n_cur < n_ctx && !g_stop_requested.load()) {
        float * logits = llama_get_logits_ith(g_context, batch.n_tokens - 1);
        if (!logits) {
            LOGE("Ошибка: logits == nullptr");
            break;
        }

        candidates.clear();
        for (llama_token token_id = 0; token_id < n_vocab; ++token_id) {
            candidates.emplace_back(llama_token_data{token_id, logits[token_id], 0.0f});
        }
        llama_token_data_array candidates_p = { candidates.data(), candidates.size(), false };

        if (!last_tokens.empty()) {
            llama_sample_repetition_penalties(
                g_context,
                &candidates_p,
                last_tokens.data(),
                last_tokens.size(),
                1.08f,
                0.0f,
                0.0f
            );
        }

        // Prune the vocabulary before nucleus sampling. Without top-k, top-p sorts the
        // entire 100k+ vocabulary for every token, which can make low-end Android devices
        // appear frozen for tens of minutes. Keep 40 candidates for quality/speed balance.
        llama_sample_top_k(g_context, &candidates_p, 40, 1);
        llama_sample_top_p(g_context, &candidates_p, top_p, 1);
        llama_sample_temp(g_context, &candidates_p, temperature);
        llama_token new_token_id = llama_sample_token(g_context, &candidates_p);

        // 1. Проверка на стандартный EOG / EOS / EOT токен
        if (llama_token_is_eog(g_model, new_token_id) ||
            new_token_id == llama_token_eos(g_model) ||
            new_token_id == llama_token_eot(g_model)) {
            LOGI("Генерация завершена: EOG/EOS токен %d", new_token_id);
            break;
        }

        char piece_buf[256];
        int n_chars = llama_token_to_piece(g_model, new_token_id, piece_buf, sizeof(piece_buf), 0, true);
        if (n_chars <= 0) {
            batch.n_tokens = 0;
            batch_add_token(batch, new_token_id, n_cur, { 0 }, true);
            if (llama_decode(g_context, batch) != 0) break;
            n_cur++;
            generated_count++;
            continue;
        }

        std::string piece(piece_buf, n_chars);

        // 2. Строгая проверка на служебные стоп-токены разметки диалога
        if (piece.find("<|") != std::string::npos ||
            piece.find("<｜") != std::string::npos ||
            piece == "</s>" ||
            piece == "<end_of_turn>" ||
            piece == "[|im_end|]") {
            LOGI("Генерация завершена по стоп-токену в piece: '%s'", piece.c_str());
            break;
        }

        // 3. Проверка на случай разбиения служебного тега между токенами в full_response
        full_response += piece;
        size_t cut_pos = std::string::npos;
        size_t p1 = full_response.rfind("<|");
        if (p1 != std::string::npos && full_response.size() >= piece.size() + 4 && p1 >= full_response.size() - piece.size() - 4) {
            cut_pos = p1;
        } else if (p1 != std::string::npos && full_response.size() < piece.size() + 4) {
            cut_pos = p1;
        }
        size_t p2 = full_response.rfind("<｜");
        if (p2 != std::string::npos && (full_response.size() < piece.size() + 8 || p2 >= full_response.size() - piece.size() - 8)) {
            cut_pos = (cut_pos == std::string::npos) ? p2 : std::min(cut_pos, p2);
        }

        if (cut_pos != std::string::npos) {
            full_response = full_response.substr(0, cut_pos);
            LOGI("Отсечен стоп-маркер в хвосте ответа на позиции %zu", cut_pos);
            break;
        }

        // 4. Безопасная потоковая отправка полных UTF-8 символов подписчику (Compose UI)
        utf8_pending += piece;
        size_t emit_len = valid_utf8_prefix_len(utf8_pending);
        if (emit_len > 0) {
            std::string ready_chunk = utf8_pending.substr(0, emit_len);
            utf8_pending.erase(0, emit_len);
            if (callback_obj != nullptr && on_token_method != nullptr) {
                jstring piece_jstr = utf8_to_jstring(env, ready_chunk);
                env->CallVoidMethod(callback_obj, on_token_method, piece_jstr);
                env->DeleteLocalRef(piece_jstr);
            }
        }

        // 5. В буфер штрафов добавляем только смысловые токены
        if (!llama_token_is_control(g_model, new_token_id)) {
            if (last_tokens.size() >= 64) {
                last_tokens.erase(last_tokens.begin());
            }
            last_tokens.push_back(new_token_id);
        }

        batch.n_tokens = 0;
        batch_add_token(batch, new_token_id, n_cur, { 0 }, true);

        if (llama_decode(g_context, batch) != 0) {
            LOGE("Ошибка: сбой декодирования токена");
            break;
        }

        n_cur++;
        generated_count++;
    }

    // Безопасно удаляем ТОЛЬКО реальные висячие символы служебных тегов в хвосте (<, |, ｜),
    // НЕ затрагивая кириллицу и обычные UTF-8 символы!
    const std::string fullwidth_bar = "\xEF\xBD\x9C"; // '｜'
    while (!full_response.empty()) {
        if (full_response.back() == '<') {
            full_response.pop_back();
        } else if (full_response.back() == '|' &&
                   full_response.size() >= 2 && full_response[full_response.size() - 2] == '<') {
            full_response.erase(full_response.size() - 2);
        } else if (ends_with(full_response, fullwidth_bar) &&
                   full_response.size() > fullwidth_bar.size() &&
                   full_response[full_response.size() - fullwidth_bar.size() - 1] == '<') {
            full_response.erase(full_response.size() - fullwidth_bar.size() - 1);
        } else {
            break;
        }
    }

    llama_batch_free(batch);
    if (callback_class) env->DeleteLocalRef(callback_class);
    g_last_generated_count = generated_count;
    g_last_generation_ok = true;
    return utf8_to_jstring(env, full_response);
}

JNIEXPORT jint JNICALL
Java_com_klischa_llmnotes_LlamaBridge_nativeGenerateWithCount(
    JNIEnv *env,
    jobject thiz,
    jstring prompt_str,
    jint max_tokens,
    jfloat temperature,
    jfloat top_p,
    jobject callback_obj
) {
    // nativeGenerate takes the same recursive lock. Holding it here keeps the
    // last count associated with this invocation until it has been read.
    std::lock_guard<std::recursive_mutex> call_lock(g_generation_call_mutex);
    jstring ignored_response = Java_com_klischa_llmnotes_LlamaBridge_nativeGenerate(
        env, thiz, prompt_str, max_tokens, temperature, top_p, callback_obj
    );
    if (ignored_response != nullptr) env->DeleteLocalRef(ignored_response);
    return g_last_generation_ok ? static_cast<jint>(g_last_generated_count) : static_cast<jint>(-1);
}

} // extern "C"

#include "gguf_test_fixtures.h"
#include "generation_budget.h"

#include "llama.h"
#include <jni.h>

#include <algorithm>
#include <codecvt>
#include <condition_variable>
#include <cstdint>
#include <iostream>
#include <locale>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

// JNI entry points under test. The host harness supplies a fake backend, so no
// GGUF weights are mapped, allocated, or executed.
extern "C" {
JNIEXPORT jstring JNICALL Java_com_klischa_llmnotes_LlamaBridge_nativeLoadModelWithCapabilities(
    JNIEnv *, jobject, jstring, jint, jint, jlong);
JNIEXPORT jstring JNICALL Java_com_klischa_llmnotes_LlamaBridge_nativePreflightModel(
    JNIEnv *, jobject, jstring, jint, jlong);
JNIEXPORT jstring JNICALL Java_com_klischa_llmnotes_LlamaBridge_nativeGetModelStatus(JNIEnv *, jobject);
JNIEXPORT jint JNICALL Java_com_klischa_llmnotes_LlamaBridge_nativeGetNativeResourceCount(JNIEnv *, jobject);
JNIEXPORT void JNICALL Java_com_klischa_llmnotes_LlamaBridge_nativeStop(JNIEnv *, jobject);
JNIEXPORT void JNICALL Java_com_klischa_llmnotes_LlamaBridge_nativeUnload(JNIEnv *, jobject);
}

struct llama_model { int unused = 0; };
struct llama_context {
    uint32_t n_ctx = 0;
    uint32_t n_batch = 0;
};

namespace fake_backend {

std::mutex mutex;
std::condition_variable condition;
bool callback_entered = false;
bool release_callback = false;
bool block_callback = false;
bool fail_first_load = false;
bool mmap_supported = true;
int load_calls = 0;
int free_model_calls = 0;
int free_context_calls = 0;
bool last_use_mmap = true;
std::vector<bool> mmap_calls;
uint32_t last_context_size = 0;
uint32_t last_batch_size = 0;

void reset() {
    std::lock_guard<std::mutex> lock(mutex);
    callback_entered = false;
    release_callback = false;
    block_callback = false;
    fail_first_load = false;
    mmap_supported = true;
    load_calls = 0;
    free_model_calls = 0;
    free_context_calls = 0;
    last_use_mmap = true;
    mmap_calls.clear();
    last_context_size = 0;
    last_batch_size = 0;
}

} // namespace fake_backend

extern "C" {

llama_model_params llama_model_default_params() {
    llama_model_params params{};
    params.n_gpu_layers = 0;
    params.use_mmap = true;
    params.use_mlock = false;
    params.check_tensors = false;
    return params;
}

llama_context_params llama_context_default_params() {
    llama_context_params params{};
    params.n_ctx = 512;
    params.n_batch = 2048;
    params.n_ubatch = 512;
    params.n_seq_max = 1;
    params.type_k = GGML_TYPE_F16;
    params.type_v = GGML_TYPE_F16;
    return params;
}

llama_model * llama_load_model_from_file(const char *, llama_model_params params) {
    bool fail_load = false;
    {
        std::lock_guard<std::mutex> lock(fake_backend::mutex);
        ++fake_backend::load_calls;
        fake_backend::last_use_mmap = params.use_mmap;
        fake_backend::mmap_calls.push_back(params.use_mmap);
        fail_load = fake_backend::fail_first_load && fake_backend::load_calls == 1;
    }
    if (fail_load) return nullptr;

    if (params.progress_callback != nullptr) {
        std::unique_lock<std::mutex> lock(fake_backend::mutex);
        fake_backend::callback_entered = true;
        fake_backend::condition.notify_all();
        if (fake_backend::block_callback) {
            fake_backend::condition.wait(lock, [] { return fake_backend::release_callback; });
        }
        lock.unlock();
        if (!params.progress_callback(0.5f, params.progress_callback_user_data)) return nullptr;
    }
    return new llama_model;
}

void llama_free_model(llama_model * model) {
    if (model == nullptr) return;
    ++fake_backend::free_model_calls;
    delete model;
}

llama_context * llama_new_context_with_model(llama_model *, llama_context_params params) {
    fake_backend::last_context_size = params.n_ctx;
    fake_backend::last_batch_size = params.n_batch;
    auto * context = new llama_context;
    context->n_ctx = params.n_ctx;
    context->n_batch = params.n_batch;
    return context;
}

void llama_free(llama_context * context) {
    if (context == nullptr) return;
    ++fake_backend::free_context_calls;
    delete context;
}

uint32_t llama_n_ctx(const llama_context * context) { return context->n_ctx; }
uint32_t llama_n_batch(const llama_context * context) { return context->n_batch; }
bool llama_supports_mmap() { return fake_backend::mmap_supported; }

} // extern "C"

namespace {

int failures = 0;

void expect(bool condition, const std::string & name) {
    if (condition) {
        std::cout << "PASS: " << name << "\n";
    } else {
        ++failures;
        std::cerr << "FAIL: " << name << "\n";
    }
}

jstring make_jstring(const std::string & value) {
    auto * result = new _jobject;
    result->value.assign(value.begin(), value.end());
    return result;
}

std::string to_utf8(jstring value) {
    if (value == nullptr) return "";
    std::wstring_convert<std::codecvt_utf8_utf16<char16_t>, char16_t> converter;
    return converter.to_bytes(value->value);
}

std::string load(JNIEnv & env, const std::string & path, jlong available_ram = 2LL * 1024 * 1024 * 1024) {
    jstring input = make_jstring(path);
    jstring output = Java_com_klischa_llmnotes_LlamaBridge_nativeLoadModelWithCapabilities(
        &env, nullptr, input, 128, 2, available_ram
    );
    delete input;
    const std::string result = to_utf8(output);
    delete output;
    return result;
}

} // namespace

int main() {
    JNIEnv env;
    const std::string path = gguf_test_fixtures::write_fixture({});
    auto preflight = llama_android::inspect_gguf(path);
    expect(preflight.ok, "lifecycle fixture passes native preflight");
    expect(llama_android::prompt_token_limit(32) == 1 &&
           llama_android::prompt_token_limit(64) == 32 &&
           llama_android::prompt_token_limit(128) == 96 &&
           llama_android::prompt_token_limit(4096) == 4064,
           "small contexts never receive the legacy 64-token prompt minimum");
    expect(llama_android::generation_token_limit(32, 1, 64) == 31 &&
           llama_android::generation_token_limit(32, 32, 64) == 0 &&
           llama_android::generation_token_limit(128, 96, 64) == 32 &&
           llama_android::generation_token_limit(128, 10, 64) == 64,
           "output is capped by the remaining context without reducing short prompts");

    fake_backend::reset();
    jstring preflight_input = make_jstring(path);
    jstring preflight_output = Java_com_klischa_llmnotes_LlamaBridge_nativePreflightModel(
        &env, nullptr, preflight_input, 128, 2LL * 1024 * 1024 * 1024
    );
    const std::string preflight_json = to_utf8(preflight_output);
    delete preflight_input;
    delete preflight_output;
    expect(preflight_json.find("\"ok\":true") != std::string::npos &&
           preflight_json.find("\"modelLoaded\":false") != std::string::npos &&
           preflight_json.find("\"nativeResources\":0") != std::string::npos &&
           fake_backend::load_calls == 0 &&
           Java_com_klischa_llmnotes_LlamaBridge_nativeGetNativeResourceCount(&env, nullptr) == 0,
           "JNI preflight reads metadata without loading weights or allocating resources");

    fake_backend::reset();
    {
        std::lock_guard<std::mutex> lock(fake_backend::mutex);
        fake_backend::mmap_supported = false;
    }
    const std::string no_mmap_result = load(env, path);
    expect(no_mmap_result.find("E_MMAP_UNSUPPORTED") != std::string::npos &&
           fake_backend::load_calls == 0,
           "unsupported mmap is rejected before any MoE weight load");

    fake_backend::reset();
    std::string first = load(env, path);
    expect(first.find("\"ok\":true") != std::string::npos, "first native load succeeds");
    expect(first.find("\"contextSize\":128") != std::string::npos,
           "native result returns the actually selected context");
    expect(first.find("\"modelLoaded\":true") != std::string::npos,
           "native result publishes a complete model");
    expect(first.find("\"nativeResources\":2") != std::string::npos,
           "native result snapshots its own resource count");
    expect(Java_com_klischa_llmnotes_LlamaBridge_nativeGetNativeResourceCount(&env, nullptr) == 2,
           "successful load owns exactly one model and one context");
    expect(!fake_backend::mmap_calls.empty() &&
           std::all_of(fake_backend::mmap_calls.begin(), fake_backend::mmap_calls.end(),
                       [](bool value) { return value; }),
           "qwen2moe load never falls back to use_mmap=false");

    std::string second = load(env, path);
    expect(second.find("\"ok\":true") != std::string::npos, "repeated native load succeeds");
    expect(fake_backend::free_context_calls == 1 && fake_backend::free_model_calls == 1,
           "repeated load releases the previous model and context");
    expect(Java_com_klischa_llmnotes_LlamaBridge_nativeGetNativeResourceCount(&env, nullptr) == 2,
           "repeated load leaves exactly two native resources");

    Java_com_klischa_llmnotes_LlamaBridge_nativeUnload(&env, nullptr);
    expect(Java_com_klischa_llmnotes_LlamaBridge_nativeGetNativeResourceCount(&env, nullptr) == 0,
           "unload releases both native resources");
    expect(fake_backend::free_context_calls == 2 && fake_backend::free_model_calls == 2,
           "unload calls the backend destructors exactly once per resource");
    jstring status_string = Java_com_klischa_llmnotes_LlamaBridge_nativeGetModelStatus(&env, nullptr);
    const std::string status = to_utf8(status_string);
    delete status_string;
    expect(status.find("\"modelLoaded\":false") != std::string::npos &&
           status.find("E_MODEL_NOT_LOADED") != std::string::npos &&
           status.find("\"nativeResources\":0") != std::string::npos,
           "status reports unloaded state and zero resources after release");

    // Cancellation is delivered through the same progress callback used by
    // b3600. The fake backend pauses inside that callback until nativeStop.
    fake_backend::reset();
    {
        std::lock_guard<std::mutex> lock(fake_backend::mutex);
        fake_backend::block_callback = true;
    }
    std::string cancelled_result;
    std::thread cancelling_loader([&] { cancelled_result = load(env, path); });
    {
        std::unique_lock<std::mutex> lock(fake_backend::mutex);
        const bool entered = fake_backend::condition.wait_for(
            lock, std::chrono::seconds(5), [] { return fake_backend::callback_entered; }
        );
        expect(entered, "load reached the backend progress callback");
    }
    Java_com_klischa_llmnotes_LlamaBridge_nativeStop(&env, nullptr);
    {
        std::lock_guard<std::mutex> lock(fake_backend::mutex);
        fake_backend::release_callback = true;
        fake_backend::condition.notify_all();
    }
    cancelling_loader.join();
    expect(cancelled_result.find("E_CANCELLED") != std::string::npos,
           "nativeStop cancels an in-flight model load");
    expect(Java_com_klischa_llmnotes_LlamaBridge_nativeGetNativeResourceCount(&env, nullptr) == 0,
           "cancelled load leaves no native model or context resources");
    expect(fake_backend::mmap_calls.size() == 1 && fake_backend::mmap_calls.front(),
           "cancelled qwen2moe load also never attempts an unmapped fallback");

    // Dense regression: retain the legacy mmap fallback and dense context path.
    gguf_test_fixtures::FixtureOptions dense_options;
    dense_options.architecture = "llama";
    dense_options.dense = true;
    const std::string dense_path = gguf_test_fixtures::write_fixture(dense_options);
    {
        std::fstream stream(dense_path, std::ios::binary | std::ios::in | std::ios::out);
        stream.seekp(1024 * 1024 - 1);
        stream.put('\0');
    }
    fake_backend::reset();
    {
        std::lock_guard<std::mutex> lock(fake_backend::mutex);
        fake_backend::fail_first_load = true;
    }
    const std::string dense_result = load(env, dense_path, 0);
    expect(dense_result.find("\"ok\":true") != std::string::npos &&
           dense_result.find("\"architecture\":\"llama\"") != std::string::npos,
           "dense GGUF still loads through the legacy path");
    expect(fake_backend::mmap_calls.size() == 2 && fake_backend::mmap_calls[0] &&
           !fake_backend::mmap_calls[1],
           "dense regression retains mmap=true then mmap=false fallback");
    Java_com_klischa_llmnotes_LlamaBridge_nativeUnload(&env, nullptr);
    expect(Java_com_klischa_llmnotes_LlamaBridge_nativeGetNativeResourceCount(&env, nullptr) == 0,
           "dense unload also releases all native resources");
    std::remove(dense_path.c_str());

    std::remove(path.c_str());
    if (failures != 0) {
        std::cerr << failures << " lifecycle test(s) failed\n";
        return 1;
    }
    std::cout << "All native lifecycle tests passed\n";
    return 0;
}

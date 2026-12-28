// JNI bridge to tinyasr (on-device speech recognition, GPL-3.0-or-later).
// Wraps the C API from include/tinyasr.h with a minimal object model:
//   nativeLoad(asr, vad, lang, threads) -> "" on success, else error text
//   nativeBegin() -> "" on success
//   nativePush(float[] pcm, count) -> JSON events array (may be "[]")
//   nativeFinish() -> JSON events array
//   nativeFree() -> release models and session
#include <jni.h>
#include <android/log.h>
#include <mutex>
#include <string>
#include <cstring>

#ifdef TINYASR_ENABLED
#include "tinyasr.h"
#endif

#define TAG "TinyAsrJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#ifdef TINYASR_ENABLED

namespace {

std::mutex g_mutex;
tinyasr_models *g_models = nullptr;
tinyasr_session *g_session = nullptr;
std::string g_lang = "ru";
std::string g_last_error;

std::string copyJString(JNIEnv *env, jstring value) {
    if (value == nullptr) return std::string();
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return std::string();
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

jstring errorString(JNIEnv *env, const std::string &text) {
    return env->NewStringUTF(text.c_str());
}

std::string eventsToString(const char *json) {
    return json == nullptr ? std::string("[]") : std::string(json);
}

void dropSessionLocked() {
    if (g_session != nullptr) {
        tinyasr_session_free(g_session);
        g_session = nullptr;
    }
}

void dropModelsLocked() {
    dropSessionLocked();
    if (g_models != nullptr) {
        tinyasr_free(g_models);
        g_models = nullptr;
    }
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeLoad(
        JNIEnv *env, jclass, jstring asrPath, jstring vadPath, jstring lang, jint threads) {
    std::lock_guard<std::mutex> lock(g_mutex);
    dropModelsLocked();

    const std::string asr = copyJString(env, asrPath);
    const std::string vad = copyJString(env, vadPath);
    g_lang = copyJString(env, lang);
    if (g_lang.empty()) g_lang = "ru";

    char err[512] = {0};
    tinyasr_models *models = tinyasr_load_file(asr.c_str(), vad.c_str(), err, sizeof(err));
    if (models == nullptr) {
        g_last_error = err[0] != 0 ? err : "tinyasr_load_file failed";
        LOGE("load failed: %s", g_last_error.c_str());
        return errorString(env, g_last_error);
    }

    if (threads > 0) tinyasr_set_threads(models, static_cast<uint32_t>(threads));
    g_models = models;
    LOGI("models loaded: languages=%u chunk=%u ms", tinyasr_lang_count(models),
         tinyasr_chunk_ms(models));
    return errorString(env, "");
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeBegin(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_models == nullptr) return errorString(env, "Модель распознавания не загружена");
    dropSessionLocked();

    char err[512] = {0};
    tinyasr_session *session =
            tinyasr_session_new(g_models, g_lang.c_str(), nullptr, 0, 0, err, sizeof(err));
    if (session == nullptr) {
        g_last_error = err[0] != 0 ? err : "tinyasr_session_new failed";
        LOGE("session failed: %s", g_last_error.c_str());
        return errorString(env, g_last_error);
    }
    g_session = session;
    return errorString(env, "");
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativePush(
        JNIEnv *env, jclass, jfloatArray pcm, jint count) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_session == nullptr) return errorString(env, "[]");
    if (pcm == nullptr || count <= 0) return errorString(env, "[]");

    jfloat *samples = env->GetFloatArrayElements(pcm, nullptr);
    if (samples == nullptr) return errorString(env, "[]");
    const char *events = tinyasr_session_push(g_session, samples, static_cast<size_t>(count));
    const std::string result = eventsToString(events);
    env->ReleaseFloatArrayElements(pcm, samples, JNI_ABORT);
    return errorString(env, result);
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeFinish(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_session == nullptr) return errorString(env, "[]");
    const std::string result = eventsToString(tinyasr_session_finish(g_session));
    dropSessionLocked();
    return errorString(env, result);
}

JNIEXPORT void JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeFree(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    dropModelsLocked();
}

JNIEXPORT jint JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeChunkMs(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_models == nullptr ? 0 : static_cast<jint>(tinyasr_chunk_ms(g_models));
}

}  // extern "C"

#else  // TINYASR_ENABLED

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeLoad(
        JNIEnv *env, jclass, jstring, jstring, jstring, jint) {
    LOGE("tinyasr is not linked into this build");
    return env->NewStringUTF("Голосовой ввод не собран в этой сборке (нет libtinyasr.a)");
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeBegin(JNIEnv *env, jclass) {
    return env->NewStringUTF("Голосовой ввод недоступен");
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativePush(JNIEnv *env, jclass, jfloatArray, jint) {
    return env->NewStringUTF("[]");
}

JNIEXPORT jstring JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeFinish(JNIEnv *env, jclass) {
    return env->NewStringUTF("[]");
}

JNIEXPORT void JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeFree(JNIEnv *, jclass) {}

JNIEXPORT jint JNICALL
Java_com_klischa_llmnotes_VoiceAsr_nativeChunkMs(JNIEnv *, jclass) { return 0; }

}  // extern "C"

#endif  // TINYASR_ENABLED

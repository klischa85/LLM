#pragma once
// Host headers for compiling the JNI bridge and native unit tests on Linux.
// Real jni.h describes an opaque _jobject; the test harness needs a tiny
// in-process fake JNIEnv that stores UTF-16 strings.

#include <cstddef>
#include <cstdint>
#include <string>

#define JNIEXPORT
#define JNICALL
#define JNI_FALSE 0
#define JNI_TRUE 1

typedef int8_t jbyte;
typedef int32_t jint;
typedef int64_t jlong;
typedef float jfloat;
typedef double jdouble;
typedef uint8_t jboolean;
typedef uint16_t jchar;
typedef int32_t jsize;

class _jobject {
public:
    std::u16string value;
};

typedef _jobject *jobject;
typedef _jobject *jclass;
typedef _jobject *jstring;
typedef _jobject *jarray;
typedef _jobject *jobjectArray;
typedef _jobject *jfloatArray;
typedef void *jmethodID;

struct JNIEnv {
    jstring NewString(const jchar *unicode, jsize len) {
        auto *result = new _jobject();
        if (unicode != nullptr && len > 0) {
            result->value.assign(unicode, unicode + len);
        }
        return result;
    }

    const jchar *GetStringChars(jstring value, jboolean *is_copy) {
        if (is_copy != nullptr) *is_copy = JNI_TRUE;
        if (value == nullptr) return nullptr;
        return reinterpret_cast<const jchar *>(value->value.c_str());
    }

    void ReleaseStringChars(jstring, const jchar *) {}

    jsize GetStringLength(jstring value) {
        return value == nullptr ? 0 : static_cast<jsize>(value->value.size());
    }

    const char *GetStringUTFChars(jstring, jboolean *) { return nullptr; }
    void ReleaseStringUTFChars(jstring, const char *) {}

    // Historical regression guard: NewStringUTF was unsafe for 4-byte emoji
    // and non-ASCII error strings on ART; production code must use NewString.
    jstring NewStringUTF(const char *) { return nullptr; }

    jclass GetObjectClass(jobject) { return nullptr; }
    jmethodID GetMethodID(jclass, const char *, const char *) { return nullptr; }
    void CallVoidMethod(jobject, jmethodID, ...) {}
    jsize GetArrayLength(jarray) { return 0; }
    jobject GetObjectArrayElement(jobjectArray, jsize) { return nullptr; }
    void DeleteLocalRef(jobject) {}
};

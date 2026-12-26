package com.klischa.llmnotes

import android.util.Log
import com.klischa.llmnotes.llm.LLMFlags

/**
 * JNI-мост для взаимодействия с C++ библиотекой llama.cpp.
 * Поддерживает автоопределение встроенных шаблонов чата моделей GGUF
 * (Llama-3, Qwen, Gemma, Mistral, Phi и др.) и потоковую генерацию.
 */
object LlamaBridge {
    private const val TAG = "LlamaBridge"

    @Volatile
    var isModelLoaded: Boolean = false

    init {
        // Stage C must not initialize JNI or load a native engine merely because
        // a retained compatibility class was referenced.
        if (LLMFlags.LOCAL_GGUF_ENABLED) {
            try {
                System.loadLibrary("llama-android")
                Log.i(TAG, "Библиотека llama-android успешно загружена")
                nativeInit()
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Не удалось загрузить библиотеку llama-android: ${e.message}")
            }
        }
    }

    fun interface TokenCallback {
        fun onToken(token: String)
    }

    // Внешние нативные C++ функции
    external fun nativeInit(): Boolean
    // Возвращает пустую строку при успехе, либо текст ошибки от llama.cpp
    external fun nativeLoadModel(modelPath: String, nCtx: Int, nThreads: Int): String
    /**
     * Structured native result. [availableRamBytes] comes from
     * ActivityManager.MemoryInfo.availMem and is required for qwen2moe admission.
     */
    external fun nativeLoadModelWithCapabilities(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        availableRamBytes: Long
    ): String
    external fun nativePreflightModel(
        modelPath: String,
        nCtx: Int,
        availableRamBytes: Long
    ): String
    external fun nativeGetModelStatus(): String
    external fun nativeGetNativeResourceCount(): Int
    /** Inspect a direct path or SAF /proc/self/fd path using vocab_only=true. No prompt or inference. */
    external fun nativeInspectChatTemplate(modelPath: String): String
    external fun nativeFormatPrompt(systemPrompt: String, userPrompt: String): String
    external fun nativeFormatChat(roles: Array<String>, contents: Array<String>): String
    external fun nativeGenerate(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        callback: TokenCallback?
    ): String

    /**
     * Same generation as [nativeGenerate], but returns the native generated-token
     * count. A negative value means that generation failed before a count was
     * available; callers must then use their fallback estimate.
     */
    external fun nativeGenerateWithCount(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        callback: TokenCallback?
    ): Int
    external fun nativeStop()
    external fun nativeUnload()

    fun stopGeneration() {
        if (LLMFlags.LOCAL_GGUF_ENABLED) nativeStop()
    }
}

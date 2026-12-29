package com.klischa.llmnotes

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Обёртка над нативным C API tinyasr (распознавание речи на устройстве).
 * Модели лежат в assets/asr/ и при первом запуске копируются в filesDir/asr.
 */
object VoiceAsr {
    private const val TAG = "VoiceAsr"
    private const val ASSET_ASR = "asr/en-ru-uk.tzf"
    private const val ASSET_VAD = "asr/silero_vad.onnx"

    @Volatile
    var isLibraryLoaded: Boolean = false
        private set

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var lastError: String = ""
        private set

    init {
        isLibraryLoaded = try {
            System.loadLibrary("native-android")
            Log.i(TAG, "Нативная библиотека native-android загружена")
            true
        } catch (e: UnsatisfiedLinkError) {
            lastError = "Не удалось загрузить библиотеку: ${e.message}"
            Log.e(TAG, lastError)
            false
        }
    }

    private external fun nativeLoad(asrPath: String, vadPath: String, lang: String, threads: Int): String
    private external fun nativeBegin(): String
    private external fun nativePush(pcm: FloatArray, count: Int): String
    private external fun nativeFinish(): String
    private external fun nativeFree()
    private external fun nativeChunkMs(): Int

    /** Копирует модели из assets во внутреннюю память (один раз). */
    private fun ensureModels(context: Context): Pair<File, File>? {
        val dir = File(context.filesDir, "asr").apply { mkdirs() }
        val asr = File(dir, "en-ru-uk.tzf")
        val vad = File(dir, "silero_vad.onnx")
        try {
            if (!asr.exists() || asr.length() < 1_000_000L) copyAsset(context, ASSET_ASR, asr)
            if (!vad.exists() || vad.length() < 100_000L) copyAsset(context, ASSET_VAD, vad)
        } catch (e: Exception) {
            lastError = "Не удалось распаковать модели распознавания: ${e.message}"
            Log.e(TAG, lastError, e)
            return null
        }
        return asr to vad
    }

    private fun copyAsset(context: Context, assetPath: String, target: File) {
        context.assets.open(assetPath).use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
            }
        }
    }

    /** Загружает модели. Возвращает true при успехе; текст ошибки — в [lastError]. */
    fun load(context: Context, lang: String = "ru", threads: Int = 2): Boolean {
        if (!isLibraryLoaded) return false
        if (isLoaded) return true
        val models = ensureModels(context) ?: return false
        val error = nativeLoad(models.first.absolutePath, models.second.absolutePath, lang, threads)
        if (error.isNotEmpty()) {
            lastError = error
            Log.e(TAG, "nativeLoad: $error")
            return false
        }
        isLoaded = true
        lastError = ""
        Log.i(TAG, "Модели загружены, chunk=${nativeChunkMs()} мс")
        return true
    }

    /** Начинает новую сессию распознавания. */
    fun begin(): Boolean {
        if (!isLoaded) {
            lastError = "Модель распознавания не загружена"
            return false
        }
        val error = nativeBegin()
        if (error.isNotEmpty()) {
            lastError = error
            Log.e(TAG, "nativeBegin: $error")
            return false
        }
        return true
    }

    /** Отправляет блок PCM (16 кГц, моно, float -1..1), возвращает JSON-события. */
    fun push(pcm: FloatArray, count: Int): String = nativePush(pcm, count)

    /** Завершает сессию, возвращает оставшиеся события. */
    fun finish(): String = nativeFinish()

    /** Освобождает модели. */
    fun release() {
        if (isLibraryLoaded) nativeFree()
        isLoaded = false
    }

    fun chunkMs(): Int = if (isLibraryLoaded) nativeChunkMs() else 0
}

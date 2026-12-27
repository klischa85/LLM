package com.klischa.llmnotes.llm

import org.json.JSONObject
import java.util.Locale

/**
 * Structured result returned by the native GGUF preflight/loader.
 *
 * The native side owns model loading. This class deliberately contains no
 * Android or JNI calls, so parsing and context-budget behavior can be tested on
 * the JVM without loading a model.
 */
data class LocalModelInfo(
    val ok: Boolean,
    val errorCode: String = "NONE",
    val errorMessage: String = "",
    val architecture: String = "",
    val expertCount: Int = 0,
    val topK: Int = 0,
    val contextSize: Int = 0,
    val requestedContextSize: Int = 0,
    val batchSize: Int = 0,
    val memoryEstimateBytes: Long = 0L,
    val weightsBytes: Long = 0L,
    val kvCacheBytes: Long = 0L,
    val availableRamBytes: Long = 0L,
    val mmap: Boolean = false,
    val mmapPlanned: Boolean = false,
    val modelLoaded: Boolean = false,
    val nativeResources: Int = 0
) {
    val isQwen2Moe: Boolean
        get() = architecture == "qwen2moe"

    // A successful structured load returns the actual context size. A legacy
    // dense request (or a no-information default) does not prove that size was
    // selected, even when callers manually populate contextSize.
    val contextSizeKnown: Boolean
        get() = modelLoaded && contextSize > 0

    companion object {
        /** Returns null for legacy plain-text errors and malformed JSON. */
        fun parse(json: String): LocalModelInfo? {
            if (json.isBlank()) return null
            return try {
                val value = JSONObject(json)
                if (!value.has("ok")) return null
                LocalModelInfo(
                    ok = value.optBoolean("ok", false),
                    errorCode = value.optString("errorCode", "E_UNKNOWN"),
                    errorMessage = value.optString("errorMessage", ""),
                    architecture = value.optString("architecture", ""),
                    expertCount = value.optInt("expertCount", 0),
                    topK = value.optInt("topK", 0),
                    contextSize = value.optInt("contextSize", 0),
                    requestedContextSize = value.optInt("requestedContextSize", 0),
                    batchSize = value.optInt("batchSize", 0),
                    memoryEstimateBytes = value.optLong("memoryEstimateBytes", 0L),
                    weightsBytes = value.optLong("weightsBytes", 0L),
                    kvCacheBytes = value.optLong("kvCacheBytes", 0L),
                    availableRamBytes = value.optLong("availableRamBytes", 0L),
                    mmap = value.optBoolean("mmap", false),
                    mmapPlanned = value.optBoolean("mmapPlanned", false),
                    modelLoaded = value.optBoolean("modelLoaded", false),
                    nativeResources = value.optInt("nativeResources", 0)
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** Human-readable size for diagnostics; zero means that no estimate was supplied. */
fun formatLocalBytes(bytes: Long): String {
    if (bytes <= 0L) return "—"
    val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return String.format(Locale.US, "%.1f %s", value, units[unit])
}

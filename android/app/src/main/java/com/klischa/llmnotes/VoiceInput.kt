package com.klischa.llmnotes

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray

data class VoiceState(
    val isRecording: Boolean = false,
    val isPreparing: Boolean = false,
    val partialText: String = "",
    val error: String? = null
)

/**
 * Захват микрофона (AudioRecord, 16 кГц моно) и потоковое распознавание через tinyasr.
 * События tinyasr: commit / partial / replace / eou — см. include/tinyasr.h.
 */
class VoiceInput(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val _state = MutableStateFlow(VoiceState())
    val state: StateFlow<VoiceState> = _state

    private var job: Job? = null
    @Volatile private var cancelled = false

    /** Итоговый распознанный текст передаётся сюда. */
    var onFinalText: ((String) -> Unit)? = null

    private val sampleRate = 16000

    @SuppressLint("MissingPermission")
    fun start(lang: String = "ru") {
        if (_state.value.isRecording || _state.value.isPreparing) return
        cancelled = false
        _state.value = VoiceState(isPreparing = true)

        job = scope.launch(Dispatchers.Default) {
            try {
                if (!VoiceAsr.load(context, lang)) {
                    _state.value = VoiceState(error = VoiceAsr.lastError.ifBlank { "Не удалось загрузить модель" })
                    return@launch
                }
                if (!VoiceAsr.begin()) {
                    _state.value = VoiceState(error = VoiceAsr.lastError.ifBlank { "Не удалось начать распознавание" })
                    return@launch
                }

                val minBuffer = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuffer <= 0) {
                    _state.value = VoiceState(error = "Микрофон недоступен")
                    return@launch
                }
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuffer, sampleRate * 2)
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    _state.value = VoiceState(error = "Не удалось открыть микрофон")
                    return@launch
                }

                recorder.startRecording()
                _state.value = VoiceState(isRecording = true, partialText = "")

                val chunkFloats = 1600 // 100 мс
                val shorts = ShortArray(chunkFloats)
                val floats = FloatArray(chunkFloats)
                val committed = StringBuilder()
                val partial = StringBuilder()

                while (isActive && !cancelled) {
                    val read = recorder.read(shorts, 0, chunkFloats)
                    if (read <= 0) continue
                    for (i in 0 until read) floats[i] = shorts[i] / 32768f
                    val events = VoiceAsr.push(floats, read)
                    if (events.isNotBlank() && events != "[]") {
                        applyEvents(events, committed, partial)
                        _state.value = VoiceState(
                            isRecording = true,
                            partialText = partial.toString().ifBlank { committed.toString() }
                        )
                    }
                }

                recorder.stop()
                recorder.release()

                val tail = VoiceAsr.finish()
                if (tail.isNotBlank() && tail != "[]") applyEvents(tail, committed, partial)
                val text = committed.toString().trim().ifBlank { partial.toString().trim() }
                _state.value = VoiceState(isRecording = false)
                if (text.isNotBlank()) onFinalText?.invoke(text)
            } catch (e: Exception) {
                Log.e(TAG, "voice input failed", e)
                _state.value = VoiceState(error = e.message ?: "Ошибка записи")
            }
        }
    }

    fun stop() {
        cancelled = true
        job?.cancel()
        job = null
    }

    private fun applyEvents(json: String, committed: StringBuilder, partial: StringBuilder) {
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val event = array.optJSONObject(i) ?: continue
                when (event.optString("type")) {
                    "commit" -> {
                        val text = wordsText(event.optJSONArray("words"))
                        if (text.isNotBlank()) {
                            if (committed.isNotEmpty()) committed.append(' ')
                            committed.append(text)
                        }
                        partial.setLength(0)
                    }
                    "replace" -> {
                        val text = wordsText(event.optJSONArray("words"))
                        committed.setLength(0)
                        committed.append(text)
                        partial.setLength(0)
                    }
                    "partial", "eou" -> {
                        val open = wordsText(event.optJSONArray("open"))
                        val tail = wordsText(event.optJSONArray("tail"))
                        partial.setLength(0)
                        partial.append(open)
                        if (tail.isNotBlank()) {
                            if (partial.isNotEmpty()) partial.append(' ')
                            partial.append(tail)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "bad tinyasr json: $json", e)
        }
    }

    private fun wordsText(words: JSONArray?): String {
        if (words == null) return ""
        val builder = StringBuilder()
        for (i in 0 until words.length()) {
            val word = words.optJSONObject(i)?.optString("text").orEmpty()
            if (word.isBlank()) continue
            if (builder.isNotEmpty()) builder.append(' ')
            builder.append(word)
        }
        return builder.toString()
    }

    companion object {
        private const val TAG = "VoiceInput"
    }
}

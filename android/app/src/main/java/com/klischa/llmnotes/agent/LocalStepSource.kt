package com.klischa.llmnotes.agent

import com.klischa.llmnotes.LlamaBridge
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.api.ApiChatMessage

/**
 * Источник шагов для локальной GGUF-модели через llama.cpp (Этап 0).
 * Тонкая обёртка над [LlamaBridge]: история конвертируется в роли/контент на
 * каждом шаге, как раньше в ветке 2 `sendMessage`. Отсечение по STOP_MARKERS
 * (остановка нативной генерации) сохранено: движку передаётся только часть
 * куска до маркера.
 */
class LocalStepSource(
    private val temperature: Float,
    private val topP: Float,
    private val isCancelled: () -> Boolean
) : AgentStepSource {

    override suspend fun generateStep(
        history: List<ApiChatMessage>,
        onToken: (String) -> Unit
    ): AgentStepOutcome {
        val formattedPrompt = LlamaBridge.nativeFormatChat(
            history.map { it.role }.toTypedArray(),
            history.map { it.content }.toTypedArray()
        )
        val mirror = StringBuilder()

        LlamaBridge.nativeGenerate(
            formattedPrompt,
            2048,
            temperature,
            topP,
            LlamaBridge.TokenCallback { tokenPiece ->
                if (!isCancelled()) {
                    mirror.append(tokenPiece)
                    val markerIndex = ThoughtParser.STOP_MARKERS.firstNotNullOfOrNull { marker ->
                        mirror.indexOf(marker).takeIf { it != -1 }
                    }
                    if (markerIndex != null) {
                        LlamaBridge.stopGeneration()
                        // Передаём только часть куска до маркера; остальное отбрасывается,
                        // как раньше при обрезании stepBuilder по STOP_MARKERS.
                        val visible = tokenPiece.take(
                            (markerIndex - (mirror.length - tokenPiece.length)).coerceIn(0, tokenPiece.length)
                        )
                        mirror.setLength(markerIndex)
                        if (visible.isNotEmpty()) onToken(visible)
                    } else {
                        onToken(tokenPiece)
                    }
                }
            }
        )
        return AgentStepOutcome()
    }
}

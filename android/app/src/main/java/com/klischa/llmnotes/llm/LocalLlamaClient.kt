package com.klischa.llmnotes.llm

import com.klischa.llmnotes.LlamaBridge
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.agent.ToolDefinition
import com.klischa.llmnotes.api.ApiChatMessage

/**
 * Клиент локальной GGUF-модели через llama.cpp (Этап 1), за фичефлагом
 * [LLMFlags.LOCAL_GGUF_ENABLED]. История конвертируется в роли/контент на
 * каждом шаге, как раньше в ветке 2 `sendMessage`. Отсечение по STOP_MARKERS
 * (остановка нативной генерации) сохранено: движку передаётся только часть
 * куска до маркера.
 */
class LocalLlamaClient(
    private val temperature: Float,
    private val topP: Float
) : ModelClient {

    override val id: String = "local-llama"

    override val capabilities: ModelCapabilities = ModelCapabilities(
        isLocal = true,
        supportsNativeToolCalls = false,
        supportsLengthContinuation = false,
        summarizeOnStepLimit = false,
        supportsVision = false,
        historyLimit = 6,
        // nativeLoadModel создаёт контекст 4096; под ответ резервируем 2048 токенов.
        contextWindowTokens = 4_096,
        reservedOutputTokens = 2_048,
        compactSkills = true,
        observationMaxChars = 4000,
        malformedAnswerPreviewChars = 200,
        notifyObservationStep = false,
        recovery = RecoveryPrompts.local(),
        maxRunTokens = 4_096
    )

    override suspend fun stream(
        messages: List<ApiChatMessage>,
        // Нативные tools локальная модель не поддерживает: только текстовый <tool_call>.
        @Suppress("UNUSED_PARAMETER") tools: List<ToolDefinition>,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        maxTokens: Int?
    ): ModelStreamResult {
        require(maxTokens == null || maxTokens > 0) { "maxTokens must be positive" }
        val formattedPrompt = LlamaBridge.nativeFormatChat(
            messages.map { it.role }.toTypedArray(),
            messages.map { it.content }.toTypedArray()
        )
        val mirror = StringBuilder()

        val generatedCount = LlamaBridge.nativeGenerateWithCount(
            formattedPrompt,
            maxTokens ?: 2_048,
            temperature,
            topP,
            LlamaBridge.TokenCallback { tokenPiece ->
                if (isCancelled()) {
                    // Callback suppression alone не останавливает native generate:
                    // иначе max tokens/local cancellation ждёт собственный лимит модели.
                    LlamaBridge.stopGeneration()
                } else {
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
        return if (generatedCount >= 0) {
            ModelStreamResult(generatedTokenCount = generatedCount)
        } else {
            // Native errors are not usage counts; retain the text-estimate fallback.
            ModelStreamResult()
        }
    }
}

package com.klischa.llmnotes.llm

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
        @Suppress("UNUSED_PARAMETER") tools: List<ToolDefinition>,
        @Suppress("UNUSED_PARAMETER") onToken: (String) -> Unit,
        @Suppress("UNUSED_PARAMETER") isCancelled: () -> Boolean,
        @Suppress("UNUSED_PARAMETER") maxTokens: Int?
    ): ModelStreamResult {
        check(LLMFlags.LOCAL_GGUF_ENABLED) {
            "Local GGUF inference is disabled in stage C"
        }
        // Native sources remain in the project, but stage C never calls them.
        return ModelStreamResult()
    }
}

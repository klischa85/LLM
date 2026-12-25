package com.klischa.llmnotes.llm

import com.klischa.llmnotes.agent.ToolDefinition
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.api.LLMProviderType
import com.klischa.llmnotes.api.OpenCodeClient

/**
 * Клиент всех OpenAI-совместимых провайдеров (Этап 1): DeepSeek, OpenRouter,
 * Groq, OpenCode Zen/Go, Gemini, свой Base URL и нативный Anthropic Messages API
 * (последний выбирается внутри [OpenCodeClient] по `provider.isAnthropicNative`).
 * Тонкая обёртка: движок получает `finishReason` и нативные `tool_calls`.
 */
class OpenAiCompatibleClient(
    private val provider: LLMProviderType,
    private val apiKey: String,
    private val model: String,
    private val conversationId: String,
    private val temperature: Float,
    private val customBaseUrl: String,
    private val thinkingEnabled: Boolean
) : ModelClient {

    override val id: String = "openai-compatible:${provider.name.lowercase()}"

    private val contextWindowTokens = OpenCodeClient.contextWindowTokens(provider, model, customBaseUrl)
    private val contextLimitTokens = OpenCodeClient.contextLimitTokens(provider, model, customBaseUrl)
    private val inputWindowTokens = OpenCodeClient.inputWindowTokens(provider, model, customBaseUrl)
    private val outputTokens = OpenCodeClient.outputTokenLimit(provider, model, customBaseUrl)
    private val contextWindowMetadataKnown =
        OpenCodeClient.hasReportedContextWindow(provider, model, customBaseUrl)
    private val reservedOutputTokens = (contextWindowTokens / 4)
        .coerceIn(1_024, 8_192)
        .coerceAtMost((contextWindowTokens / 2).coerceAtLeast(1))

    override val capabilities: ModelCapabilities = ModelCapabilities(
        contextWindowTokens = contextWindowTokens,
        contextLimitTokens = contextLimitTokens,
        contextInputWindowTokens = inputWindowTokens,
        contextOutputTokens = outputTokens,
        contextWindowMetadataKnown = contextWindowMetadataKnown,
        reservedOutputTokens = reservedOutputTokens,
        isLocal = false,
        // Cloud transports advertise native tools where supported. A provider
        // rejection falls back to the existing textual protocol.
        supportsNativeToolCalls = true,
        supportsLengthContinuation = true,
        summarizeOnStepLimit = true,
        supportsVision = provider.supportsVision,
        historyLimit = 10,
        compactSkills = false,
        observationMaxChars = null,
        malformedAnswerPreviewChars = 400,
        notifyObservationStep = true,
        recovery = RecoveryPrompts.cloud()
    )

    override suspend fun stream(
        messages: List<ApiChatMessage>,
        tools: List<ToolDefinition>,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        maxTokens: Int?
    ): ModelStreamResult {
        val result = OpenCodeClient.streamChatCompletions(
            provider = provider,
            apiKey = apiKey,
            model = model,
            messages = messages,
            conversationId = conversationId,
            temperature = temperature,
            customBaseUrl = customBaseUrl,
            thinkingEnabled = thinkingEnabled,
            tools = tools,
            onToken = onToken,
            isCancelled = isCancelled,
            maxTokens = maxTokens,
        )
        return ModelStreamResult(
            finishReason = result.finishReason,
            nativeToolCalls = result.nativeToolCalls,
            generatedTokenCount = result.generatedTokenCount
        )
    }
}

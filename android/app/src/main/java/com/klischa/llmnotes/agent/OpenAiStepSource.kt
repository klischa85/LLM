package com.klischa.llmnotes.agent

import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.api.LLMProviderType
import com.klischa.llmnotes.api.OpenCodeClient

/**
 * Источник шагов для облачных OpenAI-совместимых провайдеров (Этап 0).
 * Тонкая обёртка над [OpenCodeClient.streamChatCompletions]: движок получает
 * `finishReason` и нативные `tool_calls`, как раньше в ветке 1 `sendMessage`.
 */
class OpenAiStepSource(
    private val provider: LLMProviderType,
    private val apiKey: String,
    private val model: String,
    private val conversationId: String,
    private val temperature: Float,
    private val customBaseUrl: String,
    private val thinkingEnabled: Boolean,
    private val isCancelled: () -> Boolean
) : AgentStepSource {

    override suspend fun generateStep(
        history: List<ApiChatMessage>,
        onToken: (String) -> Unit
    ): AgentStepOutcome {
        val result = OpenCodeClient.streamChatCompletions(
            provider = provider,
            apiKey = apiKey,
            model = model,
            messages = history,
            conversationId = conversationId,
            temperature = temperature,
            customBaseUrl = customBaseUrl,
            thinkingEnabled = thinkingEnabled,
            onToken = onToken,
            isCancelled = isCancelled
        )
        return AgentStepOutcome(
            finishReason = result.finishReason,
            nativeToolCalls = result.nativeToolCalls
        )
    }
}

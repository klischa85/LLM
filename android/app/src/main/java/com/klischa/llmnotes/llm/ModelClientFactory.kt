package com.klischa.llmnotes.llm

import com.klischa.llmnotes.api.LLMProviderType

/** Готовность облачного провайдера: выбор и ключ проверяются до создания [ModelClient]. */
sealed interface ModelReadiness {
    data object Ready : ModelReadiness
    data object MissingBaseUrl : ModelReadiness
    data object MissingApiKey : ModelReadiness
}

/**
 * Создаёт клиент облачного провайдера. Локальные GGUF-модели не поддерживаются.
 */
object ModelClientFactory {

    fun readiness(
        provider: LLMProviderType,
        customBaseUrl: String,
        hasCurrentApiKey: Boolean
    ): ModelReadiness {
        return when {
            provider == LLMProviderType.CUSTOM_OPENAI &&
                (customBaseUrl.isBlank() || com.klischa.llmnotes.api.OpenCodeClient.customBaseUrlError(customBaseUrl) != null) ->
                ModelReadiness.MissingBaseUrl
            provider.requiresApiKey && !hasCurrentApiKey -> ModelReadiness.MissingApiKey
            else -> ModelReadiness.Ready
        }
    }

    fun create(
        provider: LLMProviderType,
        apiKey: String,
        model: String,
        temperature: Float,
        customBaseUrl: String,
        thinkingEnabled: Boolean,
        conversationId: String
    ): ModelClient {
        return when (provider) {
            // Веб-провайдер DeepSeek не имеет messages-based ModelClient: он идёт
            // через WebView и DeepSeekWebController.runToolLoop.
            LLMProviderType.DEEPSEEK_WEB -> throw IllegalStateException(
                "DEEPSEEK_WEB has no messages-based ModelClient; use DeepSeekWebController"
            )
            else -> OpenAiCompatibleClient(
                provider = provider,
                apiKey = apiKey,
                model = model,
                conversationId = conversationId,
                temperature = temperature,
                customBaseUrl = customBaseUrl,
                thinkingEnabled = thinkingEnabled
            )
        }
    }
}

package com.klischa.llmnotes.llm

import com.klischa.llmnotes.api.LLMProviderType

/** Готовность провайдера к отправке: одно место вместо разрозненных проверок в ViewModel. */
sealed interface ModelReadiness {
    data object Ready : ModelReadiness

    /** Local GGUF is retained only as a disabled compatibility result. */
    data object LocalDisabled : ModelReadiness

    data object MissingBaseUrl : ModelReadiness
    data object MissingApiKey : ModelReadiness
}

/**
 * Единственная точка, где провайдер превращается в [ModelClient].
 * Внутри логики шагов провайдер уже не проверяется — только `capabilities`.
 */
object ModelClientFactory {

    fun readiness(
        provider: LLMProviderType,
        isModelLoaded: Boolean,
        customBaseUrl: String,
        hasCurrentApiKey: Boolean
    ): ModelReadiness {
        return when {
            provider == LLMProviderType.LOCAL_GGUF -> ModelReadiness.LocalDisabled
            provider == LLMProviderType.CUSTOM_OPENAI && customBaseUrl.isBlank() ->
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
        topP: Float,
        customBaseUrl: String,
        thinkingEnabled: Boolean,
        conversationId: String
    ): ModelClient {
        return when (provider) {
            LLMProviderType.LOCAL_GGUF -> throw IllegalStateException(
                "Local GGUF inference is disabled in stage C"
            )
            // Веб-чат DeepSeek — не messages-транспорт: скрейп WebView и свой
            // DeepSeekWebController.runToolLoop, поэтому в ModelClient он не превращается.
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

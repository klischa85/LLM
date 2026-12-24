package com.klischa.llmnotes.llm

import com.klischa.llmnotes.api.LLMProviderType

/** Готовность провайдера к отправке: одно место вместо разрозненных проверок в ViewModel. */
sealed interface ModelReadiness {
    data object Ready : ModelReadiness

    /** Локальный GGUF: фичефлаг выключен или модель не загружена. Тихий отказ, как раньше. */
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
            provider == LLMProviderType.LOCAL_GGUF &&
                (!LLMFlags.LOCAL_GGUF_ENABLED || !isModelLoaded) -> ModelReadiness.LocalDisabled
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
            LLMProviderType.LOCAL_GGUF -> {
                check(LLMFlags.LOCAL_GGUF_ENABLED) {
                    "Local GGUF client is disabled by feature flag LLMFlags.LOCAL_GGUF_ENABLED"
                }
                LocalLlamaClient(temperature = temperature, topP = topP)
            }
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

package com.klischa.llmnotes.llm

import com.klischa.llmnotes.api.LLMProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelReadinessTest {

    @Test
    fun cloudReadinessChecksKeyAndValidCustomBaseUrl() {
        assertEquals(
            ModelReadiness.MissingApiKey,
            ModelClientFactory.readiness(LLMProviderType.OPENROUTER, "", false)
        )
        assertEquals(
            ModelReadiness.Ready,
            ModelClientFactory.readiness(LLMProviderType.OPENROUTER, "", true)
        )
        assertEquals(
            ModelReadiness.MissingBaseUrl,
            ModelClientFactory.readiness(LLMProviderType.CUSTOM_OPENAI, "", true)
        )
        assertEquals(
            ModelReadiness.MissingBaseUrl,
            ModelClientFactory.readiness(LLMProviderType.CUSTOM_OPENAI, "http://192.168.1.5:11434/v1", true)
        )
        assertEquals(
            ModelReadiness.Ready,
            ModelClientFactory.readiness(LLMProviderType.CUSTOM_OPENAI, "https://api.example.com/v1", false)
        )
        assertEquals(
            ModelReadiness.Ready,
            ModelClientFactory.readiness(LLMProviderType.CUSTOM_OPENAI, "http://127.0.0.1:11434/v1", false)
        )
        assertEquals(
            ModelReadiness.Ready,
            ModelClientFactory.readiness(LLMProviderType.DEEPSEEK_WEB, "", false)
        )
    }

    @Test
    fun deepSeekWebHasNoMessagesBasedClient() {
        assertThrows(IllegalStateException::class.java) {
            ModelClientFactory.create(
                provider = LLMProviderType.DEEPSEEK_WEB,
                apiKey = "",
                model = "",
                temperature = 0.6f,
                customBaseUrl = "",
                thinkingEnabled = true,
                conversationId = "test"
            )
        }
    }
}

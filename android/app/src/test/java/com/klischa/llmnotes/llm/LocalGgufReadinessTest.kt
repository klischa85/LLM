package com.klischa.llmnotes.llm

import com.klischa.llmnotes.api.LLMProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalGgufReadinessTest {

    @Test
    fun localGgufIsDisabledInStageC() {
        assertFalse(LLMFlags.LOCAL_GGUF_ENABLED)
        assertEquals(
            ModelReadiness.LocalDisabled,
            ModelClientFactory.readiness(
                provider = LLMProviderType.LOCAL_GGUF,
                isModelLoaded = true,
                customBaseUrl = "",
                hasCurrentApiKey = false
            )
        )
    }

    @Test
    fun cloudReadinessIsNotDisabledByTheLocalFeatureFlag() {
        assertEquals(
            ModelReadiness.Ready,
            ModelClientFactory.readiness(
                provider = LLMProviderType.OPENROUTER,
                isModelLoaded = false,
                customBaseUrl = "",
                hasCurrentApiKey = true
            )
        )
    }

    @Test
    fun localGgufCannotCreateANativeClient() {
        assertThrows(IllegalStateException::class.java) {
            ModelClientFactory.create(
                provider = LLMProviderType.LOCAL_GGUF,
                apiKey = "",
                model = "",
                temperature = 0.6f,
                topP = 0.9f,
                customBaseUrl = "",
                thinkingEnabled = true,
                conversationId = "test"
            )
        }
    }

    @Test
    fun localClientCannotReachNativeInference() {
        val client = LocalLlamaClient(temperature = 0.6f, topP = 0.9f)
        assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking {
                client.stream(
                    messages = emptyList(),
                    tools = emptyList(),
                    onToken = {},
                    isCancelled = { false },
                    maxTokens = null
                )
            }
        }
    }
}

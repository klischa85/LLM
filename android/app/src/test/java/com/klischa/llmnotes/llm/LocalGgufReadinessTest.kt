package com.klischa.llmnotes.llm

import com.klischa.llmnotes.api.LLMProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalGgufReadinessTest {

    @Test
    fun localGgufIsEnabledAndReadyWhenModelIsLoaded() {
        assertTrue(LLMFlags.LOCAL_GGUF_ENABLED)
        assertEquals(
            ModelReadiness.Ready,
            ModelClientFactory.readiness(
                provider = LLMProviderType.LOCAL_GGUF,
                isModelLoaded = true,
                customBaseUrl = "",
                hasCurrentApiKey = false
            )
        )
    }

    @Test
    fun localGgufWithoutLoadedModelIsRejected() {
        assertEquals(
            ModelReadiness.LocalDisabled,
            ModelClientFactory.readiness(
                provider = LLMProviderType.LOCAL_GGUF,
                isModelLoaded = false,
                customBaseUrl = "",
                hasCurrentApiKey = false
            )
        )
    }
}

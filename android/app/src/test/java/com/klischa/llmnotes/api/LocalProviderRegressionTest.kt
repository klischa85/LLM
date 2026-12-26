package com.klischa.llmnotes.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalProviderRegressionTest {

    @Test
    fun savedLocalGgufIsRestored() {
        assertEquals(
            LLMProviderType.LOCAL_GGUF,
            providerFromSavedPreference("LOCAL_GGUF")
        )
    }

    @Test
    fun unknownOrCorruptProviderFallsBackToOpenRouter() {
        assertEquals(LLMProviderType.OPENROUTER, providerFromSavedPreference(null))
        assertEquals(LLMProviderType.OPENROUTER, providerFromSavedPreference(""))
        assertEquals(LLMProviderType.OPENROUTER, providerFromSavedPreference("BROKEN_PROVIDER"))
    }

    @Test
    fun localGgufIsIncludedInAllProviders() {
        assertEquals(LLMProviderType.values().toList(), providerChoices())
        assertTrue(providerChoices().contains(LLMProviderType.LOCAL_GGUF))
    }

    @Test
    fun localGgufDoesNotRequireApiKey() {
        assertFalse(LLMProviderType.LOCAL_GGUF.requiresApiKey)
    }
}

package com.klischa.llmnotes.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalProviderRegressionTest {

    @Test
    fun savedLocalGgufIsNotRestoredAsAnActiveProvider() {
        assertNull(providerFromSavedPreference("LOCAL_GGUF"))
    }

    @Test
    fun unknownMissingOrCorruptProviderDoesNotInventOpenRouter() {
        assertNull(providerFromSavedPreference(null))
        assertNull(providerFromSavedPreference(""))
        assertNull(providerFromSavedPreference("BROKEN_PROVIDER"))
    }

    @Test
    fun localProviderIsGoneFromThePublicProviderChoices() {
        val names = LLMProviderType.values().map { it.name }
        assertFalse(names.any { it.contains("LOCAL") || it.contains("GGUF") })
        assertEquals(LLMProviderType.values().toList(), providerChoices())
        assertTrue(providerChoices().contains(LLMProviderType.OPENROUTER))
        assertTrue(providerChoices().contains(LLMProviderType.CUSTOM_OPENAI))
    }

    @Test
    fun validCloudPreferenceKeepsItsSelection() {
        assertEquals(
            LLMProviderType.GROQ,
            migrateProviderSelection("GROQ", "OPENROUTER", listOf(LLMProviderType.OPENROUTER))
        )
    }

    @Test
    fun localMigrationUsesLastConfiguredCloudProvider() {
        assertEquals(
            LLMProviderType.GROQ,
            migrateProviderSelection(
                saved = "LOCAL_GGUF",
                lastCloudProvider = "GROQ",
                configuredCloudProviders = listOf(LLMProviderType.OPENROUTER, LLMProviderType.GROQ)
            )
        )
    }

    @Test
    fun localMigrationUsesSingleConfiguredCloudProvider() {
        assertEquals(
            LLMProviderType.GEMINI,
            migrateProviderSelection(
                saved = "LOCAL_GGUF",
                lastCloudProvider = null,
                configuredCloudProviders = listOf(LLMProviderType.GEMINI)
            )
        )
    }

    @Test
    fun ambiguousLocalMigrationLeavesProviderUnselected() {
        assertNull(
            migrateProviderSelection(
                saved = "LOCAL_GGUF",
                lastCloudProvider = null,
                configuredCloudProviders = listOf(LLMProviderType.OPENROUTER, LLMProviderType.GROQ)
            )
        )
        assertNull(
            migrateProviderSelection(
                saved = "LOCAL_GGUF",
                lastCloudProvider = "OPENROUTER",
                configuredCloudProviders = listOf(LLMProviderType.GROQ)
            )
        )
    }

    @Test
    fun savedProviderIsNormalizedCaseAndWhitespaceInsensitively() {
        assertEquals(
            LLMProviderType.GEMINI,
            providerFromSavedPreference("  gemini \n")
        )
        assertNull(providerFromSavedPreference(" local_gguf "))
        assertEquals(
            LLMProviderType.GEMINI,
            migrateProviderSelection(
                saved = " local_gguf ",
                lastCloudProvider = " gemini ",
                configuredCloudProviders = listOf(LLMProviderType.GEMINI)
            )
        )
    }

    @Test
    fun localMigrationWithoutConfigurationLeavesProviderUnselected() {
        assertNull(migrateProviderSelection("LOCAL_GGUF", null, emptyList()))
    }

    @Test
    fun missingOrInvalidPreferenceDoesNotUseConfiguredProviderAsADefault() {
        assertNull(
            migrateProviderSelection(
                saved = null,
                lastCloudProvider = "GROQ",
                configuredCloudProviders = listOf(LLMProviderType.GROQ)
            )
        )
        assertNull(
            migrateProviderSelection(
                saved = "BROKEN_PROVIDER",
                lastCloudProvider = "GROQ",
                configuredCloudProviders = listOf(LLMProviderType.GROQ)
            )
        )
    }

    @Test
    fun customBaseUrlRequiresHttpsOrExactLoopbackHttp() {
        assertNull(OpenCodeClient.customBaseUrlError("https://api.together.xyz/v1"))
        assertNull(OpenCodeClient.customBaseUrlError("https://localhost.example/v1"))
        assertNull(OpenCodeClient.customBaseUrlError("http://localhost:11434/v1"))
        assertNull(OpenCodeClient.customBaseUrlError("http://127.0.0.1:11434/v1"))

        assertTrue(OpenCodeClient.customBaseUrlError("http://192.168.1.5:11434/v1") != null)
        assertTrue(OpenCodeClient.customBaseUrlError("http://127.0.0.1.evil.example/v1") != null)
        assertTrue(OpenCodeClient.customBaseUrlError("http://localhost.evil.example/v1") != null)
        assertTrue(OpenCodeClient.customBaseUrlError("http://localhost@evil.example/v1") != null)
        assertTrue(OpenCodeClient.customBaseUrlError("file:///etc/passwd") != null)
        assertTrue(OpenCodeClient.customBaseUrlError("https://user:pass@api.example.com/v1") != null)
        assertTrue(OpenCodeClient.customBaseUrlError("not a url") != null)
        assertTrue(OpenCodeClient.customBaseUrlError("") != null)

        assertEquals("", OpenCodeClient.resolveBaseUrl(LLMProviderType.CUSTOM_OPENAI, "http://192.168.1.5:11434/v1"))
        assertEquals(
            "https://api.example.com/v1",
            OpenCodeClient.resolveBaseUrl(LLMProviderType.CUSTOM_OPENAI, "https://api.example.com/v1/")
        )
        assertEquals(
            "https://api.groq.com/openai/v1",
            OpenCodeClient.resolveBaseUrl(LLMProviderType.GROQ, "https://ignored.example")
        )
    }
}

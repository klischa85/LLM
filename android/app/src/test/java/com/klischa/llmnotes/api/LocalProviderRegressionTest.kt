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
    fun localGgufIsExcludedFromAllProviderChoices() {
        assertFalse(providerChoices().contains(LLMProviderType.LOCAL_GGUF))
        assertEquals(
            LLMProviderType.values().filter { it != LLMProviderType.LOCAL_GGUF },
            providerChoices()
        )
        assertTrue(providerChoices().contains(LLMProviderType.OPENROUTER))
    }

    @Test
    fun localGgufDoesNotRequireApiKeyButCannotBeSelected() {
        assertFalse(LLMProviderType.LOCAL_GGUF.requiresApiKey)
        assertNull(providerFromSavedPreference(LLMProviderType.LOCAL_GGUF.name))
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
}

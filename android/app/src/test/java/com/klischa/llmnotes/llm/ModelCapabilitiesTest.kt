package com.klischa.llmnotes.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelCapabilitiesTest {

    @Test
    fun inputWindowIsCappedByContextLimit() {
        val capabilities = ModelCapabilities(
            contextWindowTokens = 100_000,
            contextLimitTokens = 80_000,
            contextInputWindowTokens = 90_000,
            contextWindowMetadataKnown = true,
        )

        assertEquals(80_000, capabilities.compactionWindowTokens)
    }

    @Test
    fun inputWindowCanBeSmallerThanContext() {
        val capabilities = ModelCapabilities(
            contextWindowTokens = 32_768,
            contextInputWindowTokens = 20_000,
            contextWindowMetadataKnown = true,
        )

        assertEquals(20_000, capabilities.compactionWindowTokens)
    }

    @Test
    fun unknownMetadataDoesNotEnableV2Compaction() {
        assertNull(ModelCapabilities().compactionWindowTokens)
    }
}

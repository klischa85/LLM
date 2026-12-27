package com.klischa.llmnotes.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentStepLimitTest {

    @Test
    fun unknownContextKeepsConservativeMinimum() {
        assertEquals(AgentStepLimit.MIN_STEPS, AgentStepLimit.forContext(0))
        assertEquals(AgentStepLimit.MIN_STEPS, AgentStepLimit.forContext(-1))
    }

    @Test
    fun knownContextAccountsForReservedOutput() {
        assertEquals(3, AgentStepLimit.forContext(4_096, 2_048))
        assertEquals(6, AgentStepLimit.forContext(8_192, 2_048))
        assertEquals(AgentStepLimit.MAX_STEPS, AgentStepLimit.forContext(32_768, 8_192))
    }

    @Test
    fun hugeContextIsCapped() {
        assertEquals(AgentStepLimit.MAX_STEPS, AgentStepLimit.forContext(1_000_000))
    }

    @Test
    fun exhaustedContextStopsAgent() {
        assertEquals(0, AgentStepLimit.forContext(4_096, 4_096))
        assertEquals(0, AgentStepLimit.forContext(4_096, 5_000))
    }

    @Test
    fun negativeReserveIsIgnored() {
        assertEquals(4, AgentStepLimit.forContext(4_096, -100))
    }
}

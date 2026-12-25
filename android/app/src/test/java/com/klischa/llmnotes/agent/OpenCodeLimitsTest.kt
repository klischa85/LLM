package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentStepLog
import com.klischa.llmnotes.api.ApiChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeLimitsTest {

    @Test
    fun defaultStepLimitIsUnsetLikeV2Schema() {
        assertNull(OpenCodeLimits.DEFAULT.steps)
    }

    @Test
    fun lastStepGateRequiresAConfiguredV2Boundary() {
        assertFalse(OpenCodeLimits.isLastStep(1, null))
        assertFalse(OpenCodeLimits.isLastStep(2, 3))
        assertTrue(OpenCodeLimits.isLastStep(3, 3))
        assertTrue(OpenCodeLimits.isLastStep(4, 3))
        assertTrue(OpenCodeLimits.isLastStep(1, 1))
    }

    @Test
    fun defaultCeilingUsesOpenCodeReserve() {
        // max(floor(32768 * .15), 16000) = 16000
        assertEquals(16_768L, OpenCodeLimits.compactionCeiling(32_768)!!)
        assertEquals(84_000L, OpenCodeLimits.compactionCeiling(100_000)!!)
        assertNull(OpenCodeLimits.compactionCeiling(null))
        assertNull(OpenCodeLimits.compactionCeiling(0))
    }

    @Test
    fun explicitBufferAndThresholdMatchV2() {
        val percent = OpenCodeLimits(bufferPercent = 20.0)
        assertEquals(80_000L, OpenCodeLimits.compactionCeiling(100_000, percent)!!)
        assertTrue(OpenCodeLimits.shouldCompact(80_000L, 100_000, percent))
        assertFalse(OpenCodeLimits.shouldCompact(79_999L, 100_000, percent))

        val tokens = OpenCodeLimits(bufferTokens = 12_000)
        assertEquals(88_000L, OpenCodeLimits.compactionCeiling(100_000, tokens)!!)
        assertFalse(OpenCodeLimits.shouldCompact(100_000L, null, tokens))
    }

    @Test
    fun outputLimitUsesCatalogFallbackAndInputHeadroom() {
        assertEquals(32_000, OpenCodeLimits.outputTokenLimit(100_000, null, null))
        assertEquals(256_000, OpenCodeLimits.outputTokenLimit(1_000_000, 900_000, null))

        val fitted = OpenCodeLimits.outputTokenLimit(
            contextWindowTokens = 100_000,
            outputTokens = 32_000,
            estimatedInputTokens = 50_000,
            headroom = OpenCodeLimits.WINDOW_HEADROOM,
        )
        assertEquals(32_000, fitted)
        val constrained = OpenCodeLimits.outputTokenLimit(
            contextWindowTokens = 60_000,
            outputTokens = 32_000,
            estimatedInputTokens = 59_000,
            headroom = OpenCodeLimits.WINDOW_HEADROOM,
        )
        assertEquals(1_024, constrained)
    }

    @Test
    fun outputLimitSaturatesExtremeInputEstimates() {
        val limit = OpenCodeLimits.outputTokenLimit(
            contextWindowTokens = 1_000,
            outputTokens = 32_000,
            estimatedInputTokens = Long.MAX_VALUE,
            measuredInputTokens = Long.MAX_VALUE,
        )
        assertEquals(OpenCodeLimits.OUTPUT_TOKEN_MIN, limit)
    }

    @Test
    fun summaryOutputKeepsFloorWhenEstimateMarginIsTooConservative() {
        val limit = OpenCodeLimits.summaryOutputTokenLimit(
            contextWindowTokens = 100_000,
            outputTokens = 8_192,
            estimatedInputTokens = 90_000,
        )
        assertEquals(8_192, limit)
    }

    @Test
    fun recentHistoryKeepsNewestWholeMessagesWithinBudget() {
        val messages = listOf(
            ApiChatMessage("user", "old"),
            ApiChatMessage("assistant", "answer"),
            ApiChatMessage("user", "new"),
        )
        val oneMessageBudget = ContextBuilder.estimateOpenCodeMessageTokens(messages.last()) + 1
        val retained = OpenCodeLimits.recentMessages(messages, oneMessageBudget.toInt())
        assertEquals(listOf(messages.last()), retained)
        assertTrue(OpenCodeLimits.recentMessages(messages, 0).isEmpty())
    }

    @Test
    fun compactionTailKeepsLatestExchangeWhenEverythingFits() {
        val messages = listOf(
            ApiChatMessage("user", "old question"),
            ApiChatMessage("assistant", "old answer"),
            ApiChatMessage("user", "new question"),
            ApiChatMessage("assistant", "new answer"),
        )
        val retained = OpenCodeLimits.recentMessagesForCompaction(messages, 100_000)
        assertEquals(messages.drop(2), retained)
    }

    @Test
    fun historyContentRetainsToolResults() {
        val step = AgentStepLog(
            index = 1,
            tool = "read_file",
            status = "ok",
            summary = "read",
            output = "file body",
        )
        val content = OpenCodeLimits.historyContent("answer", listOf(step))
        assertTrue(content.contains("file body"))
        assertTrue(content.contains("<tool_result"))
    }

    @Test
    fun trailingNewlineDoesNotCountAsAnExtraLine() {
        val text = "a\nb\n"
        assertEquals(text, OpenCodeLimits.truncateToolOutput(text, maxLines = 2, maxBytes = 100))
    }

    @Test
    fun toolOutputTruncationIsUtf8SafeAndBounded() {
        val input = buildString {
            repeat(3_000) { append("line-$it-🙂\n") }
        }
        val result = OpenCodeLimits.truncateToolOutput(input, maxLines = 20, maxBytes = 1_024)
        assertTrue(result.contains("OpenCode: truncated"))
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 1_024)
        assertFalse(result.contains("�"))
        assertEquals("short", OpenCodeLimits.truncateToolOutput("short", 20, 1_024))
    }

    @Test
    fun markerLikeUserContentDoesNotBypassTruncation() {
        val input = "[OpenCode: truncated]" + "🙂".repeat(2_000)
        val result = ContextBuilder.truncateToolObservationsWithOpenCode(
            input,
            OpenCodeLimits(toolOutputMaxLines = 20, toolOutputMaxBytes = 256),
        )
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 256)
        assertFalse(result.contains("�"))
    }

    @Test
    fun trailingNewlineDoesNotConsumeTailBudgetDuringTruncation() {
        val result = OpenCodeLimits.truncateToolOutput(
            text = "first\nsecond\nthird\n",
            maxLines = 2,
            maxBytes = 1_024,
        )
        assertTrue(result.contains("first"))
        assertTrue(result.contains("third"))
        assertFalse(result.contains("second"))
    }

    @Test
    fun openCodeEstimatorRoundsTextAndUsesMediaAllowance() {
        assertEquals(0L, ContextBuilder.estimateOpenCodeTextTokens(""))
        assertEquals(1L, ContextBuilder.estimateOpenCodeTextTokens("abcd"))
        assertEquals(1L, ContextBuilder.estimateOpenCodeTextTokens("abcde"))
        assertEquals(2L, ContextBuilder.estimateOpenCodeTextTokens("abcdef"))

        val image = ApiChatMessage(
            role = "user",
            content = "",
            imageDataUrls = listOf("data:image/png;base64," + "A".repeat(100)),
        )
        assertEquals(1_500L, ContextBuilder.estimateOpenCodeMessageTokens(image))
    }

    @Test
    fun summaryBudgetCapsThePreparedRequest() {
        val limit = OpenCodeLimits.summaryOutputTokenLimit(
            contextWindowTokens = 40_000,
            outputTokens = 32_000,
            estimatedInputTokens = 1_000,
            budgetTokens = 35_000,
        )
        assertEquals(5_000, limit)
    }

    @Test
    fun compactionCheckpointRestoresSummaryAndTailWithCurrentSystemPrompt() {
        val checkpoint = listOf(
            ApiChatMessage(
                role = "system",
                content = "old instructions\n${Compactor.SUMMARY_START}\nsummary\n${Compactor.SUMMARY_END}",
            ),
            ApiChatMessage("user", "retained question"),
            ApiChatMessage("assistant", "retained answer"),
        )
        val restored = Compactor.restoreHistory(checkpoint, "current instructions")
        assertEquals(3, restored.size)
        assertTrue(restored.first().content.contains("current instructions"))
        assertTrue(restored.first().content.contains("summary"))
        assertFalse(restored.first().content.contains("old instructions"))
        assertEquals(checkpoint.drop(1), restored.drop(1))
    }

    @Test
    fun retentionNoteIsUtf8SafeAndBounded() {
        val result = OpenCodeLimits.truncateToolOutput(
            text = "🙂".repeat(1_000),
            maxBytes = 256,
            retentionPath = "/tmp/full-output.txt",
        )
        assertTrue(result.contains("full output saved to /tmp/full-output.txt"))
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 256)
        assertFalse(result.contains("�"))
    }
}

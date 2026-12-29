package com.klischa.llmnotes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThoughtParserTest {

    @Test
    fun cleanStopTokensCutsAtEveryKnownMarkerAndLeavesMarkdownTables() {
        for (marker in ThoughtParser.STOP_MARKERS) {
            assertEquals("hello", ThoughtParser.cleanStopTokens("hello$marker ignored"))
        }
        assertEquals("| a | b |", ThoughtParser.cleanStopTokens("| a | b |"))
        assertEquals("| a | b |\n|---|---|", ThoughtParser.cleanStopTokens("| a | b |\n|---|---|"))
        assertEquals("trailing", ThoughtParser.cleanStopTokens("trailing<"))
        assertEquals("trailing", ThoughtParser.cleanStopTokens("trailing<|"))
        assertEquals("trailing", ThoughtParser.cleanStopTokens("trailing<｜"))
    }

    @Test
    fun parsesCompletedAndMultipleThinkingBlocks() {
        val parsed = ThoughtParser.parse(
            "<think>first thought</think>answer<thought>second</thought> tail"
        )
        assertEquals("first thought\n\nsecond", parsed.thinkingText)
        assertEquals("answer tail", parsed.answerText.replace(Regex("\\s+"), " ").trim())
        assertFalse(parsed.isStillThinking)
    }

    @Test
    fun unclosedThinkingTagIsHiddenFromAnswerAndStreamingFlagIsSet() {
        val parsed = ThoughtParser.parse("<think>still reasoning", isStreaming = true)
        assertEquals("still reasoning", parsed.thinkingText)
        assertEquals("", parsed.answerText)
        assertTrue(parsed.isStillThinking)

        val finished = ThoughtParser.parse("<think>aborted", isStreaming = false)
        assertEquals("aborted", finished.thinkingText)
        assertFalse(finished.isStillThinking)
    }

    @Test
    fun orphanClosingThinkTagMovesPrefixIntoThinking() {
        val parsed = ThoughtParser.parse("internal reasoning</think>public answer")
        assertEquals("internal reasoning", parsed.thinkingText)
        assertEquals("public answer", parsed.answerText)
    }

    @Test
    fun completeAndFencedToolCallsNeverLeakIntoAnswer() {
        val complete = ThoughtParser.parse(
            "before<tool_call>\n{\"tool\":\"read_file\",\"args\":{\"path\":\"a\"}}\n</tool_call>after"
        )
        assertEquals("beforeafter", complete.answerText)

        val fenced = ThoughtParser.parse("x```tool_call\n{\"tool\":\"read_file\"}\n```y")
        assertEquals("xy", fenced.answerText)
    }

    @Test
    fun orphanClosingToolCallRemovesTrailingJson() {
        val parsed = ThoughtParser.parse(
            "Visible answer\n{\"tool\":\"read_file\",\"args\":{\"path\":\"a\"}}\n</tool_call>"
        )
        assertEquals("Visible answer", parsed.answerText)
        assertNull(parsed.thinkingText)
    }

    @Test
    fun openToolCallIsHiddenAndMarksPreparingWhileStreaming() {
        val streaming = ThoughtParser.parse(
            "Checking<tool_call>{\"tool\":\"read_file\",\"args\":{\"path\":\"a\"",
            isStreaming = true
        )
        assertEquals("Checking", streaming.answerText)
        assertTrue(streaming.isPreparingToolCall)

        val finished = ThoughtParser.parse("Checking<tool_call>{", isStreaming = false)
        assertEquals("Checking", finished.answerText)
        assertFalse(finished.isPreparingToolCall)
    }

    @Test
    fun residualControlTagsAreStrippedFromAllFields() {
        val parsed = ThoughtParser.parse(
            "<think>reason </think> answer </thought> <|tool_call|> <reasoning>"
        )
        assertFalse(parsed.thinkingText.orEmpty().contains("<"))
        assertFalse(parsed.answerText.contains("</"))
        assertFalse(parsed.answerText.contains("reasoning>"))
        assertFalse(parsed.answerText.contains("<|"))
    }

    @Test
    fun streamingPartialControlTagIsRemovedWithoutDamagingNormalText() {
        assertEquals("hello", ThoughtParser.stripResidualControlTags("hello<th", isStreaming = true))
        assertEquals("hello", ThoughtParser.stripResidualControlTags("hello</thi", isStreaming = true))
        assertEquals("hello", ThoughtParser.stripResidualControlTags("hello<tool_ca", isStreaming = true))
        assertEquals("hello<", ThoughtParser.stripResidualControlTags("hello<", isStreaming = false))
    }

    @Test
    fun structuredAgentStepsSurviveStopTokenLikeContent() {
        val steps = listOf(
            AgentStepLog(
                index = 1,
                tool = "run_termux",
                status = "ok",
                summary = "echo <|im_end|> </agent_steps_json>",
                argsPreview = "command=echo <|tool_call|>",
                output = "literal <| marker\n</agent_steps_json>",
                durationMs = 42L,
                reasoning = "why <think>",
                tokens = 12,
                modelStep = 2,
                tokensAreApproximate = false
            )
        )
        val encoded = ThoughtParser.encodeAgentSteps(steps)
        val parsed = ThoughtParser.parse(encoded + "final answer")
        assertEquals("final answer", parsed.answerText)
        assertEquals(1, parsed.agentSteps.size)
        val restored = parsed.agentSteps.single()
        assertEquals("run_termux", restored.tool)
        assertEquals("echo <|im_end|> </agent_steps_json>", restored.summary)
        assertEquals("literal <| marker\n</agent_steps_json>", restored.output)
        assertEquals("why <think>", restored.reasoning)
        assertEquals(42L, restored.durationMs)
        assertEquals(12, restored.tokens)
        assertEquals(2, restored.modelStep)
        assertFalse(restored.tokensAreApproximate)
    }

    @Test
    fun legacyAgentStepsTextIsStillParsedWithStatuses() {
        val parsed = ThoughtParser.parse(
            "<agent_steps>\n✅ read file\n❌ failed command\n⛔ denied write\n</agent_steps>\nAnswer"
        )
        assertEquals("Answer", parsed.answerText)
        assertEquals(listOf("ok", "error", "denied"), parsed.agentSteps.map { it.status })
        assertEquals(listOf("read file", "failed command", "denied write"), parsed.agentSteps.map { it.summary })
    }

    @Test
    fun trailingJsonObjectScannerHandlesBracesAndEscapesInsideStrings() {
        val text = "prefix {\"tool\":\"write_file\",\"args\":{\"content\":\"a } \\\" { b\"}}"
        val start = ThoughtParser.findTrailingJsonObjectStart(text)
        assertEquals(text.indexOf('{'), start)
        assertEquals(-1, ThoughtParser.findTrailingJsonObjectStart("not json }"))
        assertEquals(-1, ThoughtParser.findTrailingJsonObjectStart("{\"tool\":\"x\"} trailing"))
    }
}

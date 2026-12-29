package com.klischa.llmnotes.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextToolProtocolTest {

    private val allowed = setOf("read_file", "list_dir", "run_termux")

    @Test
    fun validToolCallIsParsedWithNestedArguments() {
        val result = TextToolProtocol.parse(
            """Проверяю <tool_call>{"tool":"read_file","args":{"path":"/sdcard/a.txt","limit":5,"meta":{"x":true},"tags":["a","b"]}}</tool_call>""",
            allowed
        )
        assertTrue(result is TextToolProtocol.TextToolParseResult.Success)
        val call = (result as TextToolProtocol.TextToolParseResult.Success).calls.single()
        assertEquals("read_file", call.tool)
        assertEquals("/sdcard/a.txt", call.args.getString("path"))
        assertEquals(5, call.args.getInt("limit"))
        assertTrue(call.args.getJSONObject("meta").getBoolean("x"))
        assertEquals(JSONArray(listOf("a", "b")).toString(), call.args.getJSONArray("tags").toString())
    }

    @Test
    fun noBlocksIsNoCalls() {
        assertEquals(
            TextToolProtocol.TextToolParseResult.NoCalls,
            TextToolProtocol.parse("Just a normal answer", allowed)
        )
    }

    @Test
    fun malformedJsonIsReportedInsteadOfThrowing() {
        val result = TextToolProtocol.parse(
            """<tool_call>{"tool":"read_file","args":{broken}}</tool_call>""",
            allowed
        )
        assertTrue(result is TextToolProtocol.TextToolParseResult.Malformed)
        assertTrue((result as TextToolProtocol.TextToolParseResult.Malformed).reason.contains("JSON"))
    }

    @Test
    fun unknownOrBlankToolIsRejected() {
        val unknown = TextToolProtocol.parse(
            """<tool_call>{"tool":"delete_file","args":{"path":"/"}}</tool_call>""",
            allowed
        )
        assertTrue(unknown is TextToolProtocol.TextToolParseResult.Malformed)
        assertTrue((unknown as TextToolProtocol.TextToolParseResult.Malformed).reason.contains("delete_file"))

        val blank = TextToolProtocol.parse(
            """<tool_call>{"tool":"  ","args":{}}</tool_call>""",
            allowed
        )
        assertTrue(blank is TextToolProtocol.TextToolParseResult.Malformed)
    }

    @Test
    fun missingArgsDefaultsToEmptyObjectAndRetryPromptIncludesReason() {
        val result = TextToolProtocol.parse(
            """<tool_call>{"tool":"list_dir"}</tool_call>""",
            allowed
        )
        val call = (result as TextToolProtocol.TextToolParseResult.Success).calls.single()
        assertEquals(0, call.args.length())
        assertTrue(TextToolProtocol.retryPrompt("bad json").contains("bad json"))
        assertTrue(TextToolProtocol.retryPrompt("bad json").contains("<tool_call>"))
    }

    @Test
    fun multipleCallsPreserveOrder() {
        val result = TextToolProtocol.parse(
            """<tool_call>{"tool":"read_file","args":{"path":"a"}}</tool_call>
               <tool_call>{"tool":"list_dir","args":{"path":"."}}</tool_call>""",
            allowed
        )
        val calls = (result as TextToolProtocol.TextToolParseResult.Success).calls
        assertEquals(listOf("read_file", "list_dir"), calls.map { it.tool })
    }
}

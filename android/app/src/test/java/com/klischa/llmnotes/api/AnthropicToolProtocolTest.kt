package com.klischa.llmnotes.api

import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.agent.ToolDefinition
import com.klischa.llmnotes.agent.ToolRisk
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicToolProtocolTest {

    @Test
    fun toolSchemaUsesAnthropicInputSchema() {
        val definition = ToolDefinition(
            name = "read_file",
            description = "Read a file",
            parameters = JSONObject().put("type", "object"),
            required = listOf("path"),
            risk = ToolRisk.READ_ONLY,
        )

        val schema = AnthropicToolProtocol.toTools(listOf(definition)).getJSONObject(0)

        assertEquals("read_file", schema.getString("name"))
        assertEquals("object", schema.getJSONObject("input_schema").getString("type"))
        assertFalse(schema.has("parameters"))
    }

    @Test
    fun pairedToolHistoryBecomesMatchingNativeBlocks() {
        val args = JSONObject().put("path", "/sdcard/note.txt")
        val envelope = JSONObject().put("tool", "read_file").put("args", args)
        val messages = listOf(
            ApiChatMessage(
                role = "assistant",
                content = "<tool_call>\n$envelope\n</tool_call>",
            ),
            ApiChatMessage(
                role = "user",
                content = "<tool_result tool=\"read_file\" status=\"ok\">\nfile body\n</tool_result>\n\nContinue",
            ),
        )

        val converted = AnthropicToolProtocol.toMessages(messages, includeImages = false)
        val assistantBlocks = converted.getJSONObject(0).getJSONArray("content")
        val userBlocks = converted.getJSONObject(1).getJSONArray("content")
        val toolUse = assistantBlocks.findBlock("tool_use")
        val toolResult = userBlocks.findBlock("tool_result")

        assertEquals("read_file", toolUse.getString("name"))
        assertEquals("/sdcard/note.txt", toolUse.getJSONObject("input").getString("path"))
        assertEquals(toolUse.getString("id"), toolResult.getString("tool_use_id"))
        assertTrue(toolResult.getString("content").contains("file body"))
        assertTrue(userBlocks.toString().contains("Continue"))
    }

    @Test
    fun incompleteToolHistoryStaysTextual() {
        val envelope = JSONObject()
            .put("tool", "read_file")
            .put("args", JSONObject().put("path", "/sdcard/note.txt"))
        val messages = listOf(
            ApiChatMessage(
                role = "assistant",
                content = "<tool_call>\n$envelope\n</tool_call>",
            ),
            ApiChatMessage(role = "user", content = "No tool result was returned"),
        )

        val converted = AnthropicToolProtocol.toMessages(messages, includeImages = false)
        val assistantBlocks = converted.getJSONObject(0).getJSONArray("content")

        assertFalse(assistantBlocks.toString().contains("\"tool_use\""))
        assertTrue(assistantBlocks.toString().contains("<tool_call>"))
    }

    @Test
    fun disabledNativeConversionKeepsToolHistoryTextual() {
        val envelope = JSONObject()
            .put("tool", "read_file")
            .put("args", JSONObject().put("path", "/sdcard/note.txt"))
        val messages = listOf(
            ApiChatMessage(
                role = "assistant",
                content = "<tool_call>\n$envelope\n</tool_call>",
            ),
            ApiChatMessage(
                role = "user",
                content = "<tool_result tool=\"read_file\" status=\"ok\">file body</tool_result>",
            ),
        )

        val converted = AnthropicToolProtocol.toMessages(
            messages = messages,
            includeImages = false,
            convertToolHistory = false,
        )

        assertFalse(converted.toString().contains("\"tool_use\""))
        assertFalse(converted.toString().contains("\"tool_result\""))
        assertTrue(converted.toString().contains("<tool_call>"))
    }

    private fun JSONArray.findBlock(type: String): JSONObject {
        for (index in 0 until length()) {
            val block = getJSONObject(index)
            if (block.optString("type") == type) return block
        }
        throw AssertionError("Missing $type block in $this")
    }
}

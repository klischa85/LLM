package com.klischa.llmnotes

import com.klischa.llmnotes.agent.AgentExecutionMode
import com.klischa.llmnotes.agent.ToolRegistry
import com.klischa.llmnotes.agent.ToolRisk
import com.klischa.llmnotes.browser.BrowserSearchEngine
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolsTest {

    @Test
    fun extractsCanonicalFencedAndAlternativeToolSyntax() {
        val canonical = AgentTools.extractToolCallsDetailed(
            """<tool_call>{"tool":"read_file","args":{"path":"/sdcard/a.txt"}}</tool_call>"""
        ).calls
        assertEquals(1, canonical.size)
        assertEquals("read_file", canonical.single().tool)
        assertEquals("/sdcard/a.txt", canonical.single().args.getString("path"))

        val tagged = AgentTools.extractToolCalls(
            """<|tool_call|>{"tool":"list_dir","args":{"path":"/sdcard"}}<|/tool_call|>"""
        )
        assertEquals("list_dir", tagged.single().tool)

        val fenced = AgentTools.extractToolCalls(
            """```tool_call
{"tool":"file_info","args":{"path":"/sdcard/a"}}
```"""
        )
        assertEquals("file_info", fenced.single().tool)

        val alias = AgentTools.extractToolCalls(
            """<tool_call>{"tool":"bash","args":{"command":"echo hi"}}</tool_call>"""
        )
        assertEquals("run_termux", alias.single().tool)
    }

    @Test
    fun toolCallsInsideThinkingAreNotExecutedWhenOutsideCallExists() {
        val calls = AgentTools.extractToolCallsDetailed(
            """<think>try <tool_call>{"tool":"delete_file","args":{"path":"/sdcard/x"}}</tool_call></think>
               <tool_call>{"tool":"read_file","args":{"path":"/sdcard/a"}}</tool_call>"""
        ).calls
        assertEquals(listOf("read_file"), calls.map { it.tool })
    }

    @Test
    fun orphanClosingTagWithJsonIsRecoveredAndMalformedTailIsReported() {
        val recovered = AgentTools.extractToolCallsDetailed(
            """{"tool":"read_file","args":{"path":"/sdcard/note.txt"}}</tool_call>"""
        )
        assertEquals("read_file", recovered.calls.single().tool)

        val malformed = AgentTools.extractToolCallsDetailed("""<tool_call>{"tool":"read_file","args":""")
        assertTrue(malformed.calls.isEmpty())
        assertTrue(malformed.hadMalformedAttempt)
        assertNotNull(malformed.malformedReason)
    }

    @Test
    fun toolBlocksAreRemovedFromVisibleTextWithoutTouchingThinking() {
        val text = """<think>keep thinking</think>
            Answer
            <tool_call>{"tool":"read_file","args":{"path":"/sdcard/a"}}</tool_call>
            <|/tool_call|>"""
        val blockless = AgentTools.stripToolCallBlocks(text)
        assertTrue(blockless.contains("<think>keep thinking</think>"))
        assertTrue(blockless.contains("Answer"))
        assertFalse(blockless.contains("tool_call"))
        assertFalse(blockless.contains("read_file"))
    }

    @Test
    fun assistantHistoryTurnDropsThinkingAndKeepsCanonicalCalls() {
        val call = AgentTools.extractToolCalls(
            """<tool_call>{"tool":"read_file","args":{"path":"/sdcard/a"}}</tool_call>"""
        ).single()
        val history = AgentTools.buildAssistantTurnForHistory(
            """<think>private chain</think>Visible<tool_call>{"tool":"read_file","args":{"path":"/sdcard/a"}}</tool_call>""",
            listOf(call)
        )
        assertTrue(history.contains("Visible"))
        assertTrue(history.contains("<tool_call>"))
        assertTrue(history.contains("\"read_file\""))
        assertFalse(history.contains("private chain"))
        assertFalse(history.contains("<think>"))
    }

    @Test
    fun planPromptIsReadOnlyAndBuildPromptListsTools() {
        val plan = AgentTools.buildAgentSystemPrompt(
            termuxStatus = TermuxStatus(false, false),
            executionMode = AgentExecutionMode.PLAN
        )
        assertTrue(plan.contains("PLAN") || plan.contains("плана") || plan.contains("ПЛАН"))
        assertFalse(plan.contains("<tool_call>"))
        assertFalse(plan.contains("browser_click"))

        val build = AgentTools.buildAgentSystemPrompt(
            termuxStatus = TermuxStatus(true, true),
            searchEngine = BrowserSearchEngine.DUCKDUCKGO,
            includeTodoWrite = false
        )
        assertTrue(build.contains("<tool_call>"))
        assertTrue(build.contains("read_file"))
        assertTrue(build.contains("browser_search"))
        assertFalse(build.contains("todo_write"))
    }

    @Test
    fun dangerousTermuxCommandsAlwaysNeedConfirmationEvenInAutoMode() {
        val dangerous = AgentToolCall(
            tool = "run_termux",
            args = org.json.JSONObject().put("command", "rm -rf /"),
            rawJson = "{}"
        )
        assertTrue(AgentTools.isAlwaysConfirm(dangerous))
        assertTrue(AgentTools.needsConfirmation(dangerous, AgentConfirmationMode.AUTO))

        val safe = AgentToolCall(
            tool = "run_termux",
            args = org.json.JSONObject().put("command", "echo hello"),
            rawJson = "{}"
        )
        assertFalse(AgentTools.isAlwaysConfirm(safe))
        assertFalse(AgentTools.needsConfirmation(safe, AgentConfirmationMode.AUTO))

        // Безопасный allowlist — fail-closed: удаление/скрипты/обфускация требуют подтверждения.
        for (cmd in listOf("rm file.txt", "rm\${IFS}-rf\${IFS}/", "find /sdcard -delete", "python3 -c 'print(1)'")) {
            val call = AgentToolCall(
                tool = "run_termux",
                args = org.json.JSONObject().put("command", cmd),
                rawJson = "{}"
            )
            assertTrue("expected confirmation for $cmd", AgentTools.isAlwaysConfirm(call))
            assertTrue("expected confirmation in AUTO for $cmd", AgentTools.needsConfirmation(call, AgentConfirmationMode.AUTO))
        }
    }

    @Test
    fun registryNamesAndSchemasAreConsistentAndUnique() {
        val names = ToolRegistry.all.map { it.name }
        assertEquals(names.size, names.toSet().size)
        for (definition in ToolRegistry.all) {
            val schema = definition.parameters
            assertEquals("${definition.name} schema type", "object", schema.optString("type"))
            val properties = schema.optJSONObject("properties")
            assertNotNull("${definition.name} has no properties", properties)
            for (required in definition.required) {
                assertTrue(
                    "${definition.name} requires missing property $required",
                    properties!!.has(required)
                )
            }
            assertTrue(definition.description.isNotBlank())
            assertFalse(definition.exampleArgs.toString().isBlank())
        }
        assertNotNull(ToolRegistry.byName("read_file"))
        assertEquals(ToolRisk.READ_ONLY, ToolRegistry.riskOf("read_file"))
        assertEquals(ToolRisk.DESTRUCTIVE, ToolRegistry.riskOf("delete_file"))
    }

    @Test
    fun optionalIntegerSchemaFieldsDoNotEmitNullDefaults() {
        val readFile = ToolRegistry.byName("read_file")!!
        val limit = readFile.parameters.getJSONObject("properties").getJSONObject("limit")
        assertEquals("integer", limit.getString("type"))
        assertFalse(limit.has("default") && limit.isNull("default"))

        val openAi = ToolRegistry.toOpenAiTools(listOf(readFile))
        val function = openAi.getJSONObject(0).getJSONObject("function")
        assertEquals("read_file", function.getString("name"))
        assertTrue(function.getJSONObject("parameters").has("properties"))
    }
}

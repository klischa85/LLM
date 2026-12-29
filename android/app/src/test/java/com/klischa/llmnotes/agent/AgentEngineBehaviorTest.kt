package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.llm.ModelCapabilities
import com.klischa.llmnotes.llm.ModelClient
import com.klischa.llmnotes.llm.ModelStreamResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentEngineBehaviorTest {

    private data class FakeResponse(
        val pieces: List<String> = emptyList(),
        val result: ModelStreamResult = ModelStreamResult()
    )

    private class RecordingClient(
        private val responses: List<FakeResponse>,
        private val clientCapabilities: ModelCapabilities = ModelCapabilities(
            supportsNativeToolCalls = true,
            supportsLengthContinuation = false,
            summarizeOnStepLimit = false
        )
    ) : ModelClient {
        override val id: String = "recording"
        override val capabilities: ModelCapabilities
            get() = clientCapabilities
        val seenMessages = mutableListOf<List<ApiChatMessage>>()
        val seenTools = mutableListOf<List<ToolDefinition>>()
        private var index = 0

        override suspend fun stream(
            messages: List<ApiChatMessage>,
            tools: List<ToolDefinition>,
            onToken: (String) -> Unit,
            isCancelled: () -> Boolean,
            maxTokens: Int?
        ): ModelStreamResult {
            seenMessages += messages
            seenTools += tools
            val response = responses[index++]
            response.pieces.forEach(onToken)
            return response.result
        }
    }

    private class RecordingExecutor(
        private val failWith: Exception? = null
    ) : AgentToolExecutor {
        override val timeoutIncludesApproval: Boolean = false
        val received = mutableListOf<List<AgentToolCall>>()

        override suspend fun executeBatch(
            calls: List<AgentToolCall>,
            reasoningText: String,
            isCancelled: () -> Boolean,
            modelStep: Int,
            tokens: Int?
        ): AgentToolBatchResult {
            received += calls
            if (failWith != null) throw failWith
            return AgentToolBatchResult(
                calls.joinToString("\n") {
                    "<tool_result tool=\"${it.tool}\" status=\"ok\">done ${it.tool}</tool_result>"
                }
            )
        }
    }

    private val statuses = mutableListOf<String>()
    private val sink = object : AgentEventSink {
        override fun onLiveText(
            displayText: String,
            totalTokens: Int,
            elapsedSeconds: Float,
            tokensPerSecond: Float
        ) = Unit

        override fun onStatus(message: String) {
            statuses += message
        }
    }

    private fun run(
        client: ModelClient,
        executor: AgentToolExecutor = RecordingExecutor(),
        config: AgentEngineConfig = AgentEngineConfig(
            maxSteps = 3,
            agentEnabled = true,
            supportsNativeToolCalls = true,
            supportsLengthContinuation = false,
            summarizeOnStepLimit = false,
            maxTokens = Int.MAX_VALUE
        ),
        history: List<ApiChatMessage> = listOf(ApiChatMessage("user", "go"))
    ) = runBlocking {
        AgentEngine.run(
            session = AgentSession(),
            initialHistory = history,
            modelClient = client,
            toolExecutor = executor,
            config = config,
            isCancelled = { false },
            sink = sink
        )
    }

    @Test
    fun planModeNeverExecutesNativeOrTextualToolCalls() {
        val call = AgentToolCall("delete_file", JSONObject("""{"path":"/sdcard/x"}"""), "{}")
        val client = RecordingClient(
            listOf(
                FakeResponse(
                    pieces = listOf("PLAN: inspect only"),
                    result = ModelStreamResult(nativeToolCalls = listOf(call), finishReason = "tool_calls")
                )
            )
        )
        val executor = RecordingExecutor()
        val result = run(
            client = client,
            executor = executor,
            config = AgentEngineConfig(
                maxSteps = 2,
                agentEnabled = true,
                executionMode = AgentExecutionMode.PLAN,
                supportsNativeToolCalls = true,
                maxTokens = Int.MAX_VALUE
            )
        )
        assertTrue(executor.received.isEmpty())
        assertTrue(result.finalText.contains("PLAN: inspect only"))
        assertTrue(result.steps.none { it.tool == "delete_file" })
    }

    @Test
    fun restrictedToolsAreDeniedBeforeExecutorAndVisibleInHistory() {
        val read = AgentToolCall("read_file", JSONObject().put("path", "/sdcard/a"), "{}")
        val del = AgentToolCall("delete_file", JSONObject().put("path", "/sdcard/a"), "{}")
        val client = RecordingClient(
            listOf(
                FakeResponse(result = ModelStreamResult(nativeToolCalls = listOf(del, read))),
                FakeResponse(pieces = listOf("finished"))
            )
        )
        val executor = RecordingExecutor()
        val result = run(
            client = client,
            executor = executor,
            config = AgentEngineConfig(
                maxSteps = 3,
                agentEnabled = true,
                supportsNativeToolCalls = true,
                allowedToolNames = setOf("read_file"),
                maxTokens = Int.MAX_VALUE
            )
        )
        assertEquals(listOf(listOf(read)), executor.received)
        assertTrue(result.steps.any { it.tool == "delete_file" && it.status == "denied" })
        val followUp = client.seenMessages[1].last().content
        assertTrue(followUp.contains("status=\"denied\""))
        assertTrue(followUp.contains("status=\"ok\""))
        assertTrue(result.finalText.contains("finished"))
    }

    @Test
    fun repeatedIdenticalCallStopsAgentBeforeReExecuting() {
        val call = AgentToolCall("read_file", JSONObject().put("path", "/sdcard/a"), "{}")
        val client = RecordingClient(
            listOf(
                FakeResponse(result = ModelStreamResult(nativeToolCalls = listOf(call))),
                FakeResponse(result = ModelStreamResult(nativeToolCalls = listOf(call))),
                FakeResponse(pieces = listOf("should not run"))
            )
        )
        val executor = RecordingExecutor()
        val result = run(
            client = client,
            executor = executor,
            config = AgentEngineConfig(
                maxSteps = 5,
                agentEnabled = true,
                supportsNativeToolCalls = true,
                maxConsecutiveIdenticalCalls = 2,
                maxTokens = Int.MAX_VALUE
            )
        )
        assertEquals(AgentStopReason.REPEATED_CALL, result.stopReason)
        assertEquals(1, executor.received.size)
    }

    @Test
    fun blankResponseTriggersRecoveryPromptAndRetry() {
        val client = RecordingClient(
            listOf(
                FakeResponse(pieces = emptyList(), result = ModelStreamResult(finishReason = "stop")),
                FakeResponse(pieces = listOf("recovered answer"))
            )
        )
        val result = run(
            client = client,
            config = AgentEngineConfig(
                maxSteps = 3,
                agentEnabled = true,
                maxConsecutiveRecoveries = 1,
                blankPrompt = { "PLEASE_ANSWER" },
                blankStatus = "BLANK_STATUS",
                maxTokens = Int.MAX_VALUE
            )
        )
        assertTrue(result.finalText.contains("recovered answer"))
        assertTrue(statuses.contains("BLANK_STATUS"))
        assertTrue(client.seenMessages[1].last().content.contains("PLEASE_ANSWER"))
    }

    @Test
    fun malformedToolCallTriggersSingleRecoveryWithoutExecution() {
        val client = RecordingClient(
            listOf(
                FakeResponse(pieces = listOf("""<tool_call>{"tool":"read_file","args":""")),
                FakeResponse(pieces = listOf("fixed answer"))
            )
        )
        val executor = RecordingExecutor()
        val result = run(
            client = client,
            executor = executor,
            config = AgentEngineConfig(
                maxSteps = 3,
                agentEnabled = true,
                supportsNativeToolCalls = false,
                maxConsecutiveRecoveries = 1,
                malformedPrompt = { reason -> "FIX_JSON:${reason.orEmpty()}" },
                malformedStatus = { "MALFORMED_$it" },
                maxTokens = Int.MAX_VALUE
            )
        )
        assertTrue(executor.received.isEmpty())
        assertTrue(result.finalText.contains("fixed answer"))
        assertTrue(client.seenMessages[1].last().content.startsWith("FIX_JSON:"))
        assertTrue(statuses.any { it.startsWith("MALFORMED_") })
    }

    @Test
    fun lengthFinishContinuesOnceAndJoinsParts() {
        val client = RecordingClient(
            listOf(
                FakeResponse(
                    pieces = listOf("part one"),
                    result = ModelStreamResult(finishReason = "length")
                ),
                FakeResponse(pieces = listOf("part two"))
            ),
            clientCapabilities = ModelCapabilities(
                supportsNativeToolCalls = false,
                supportsLengthContinuation = true,
                summarizeOnStepLimit = false
            )
        )
        val result = run(
            client = client,
            config = AgentEngineConfig(
                maxSteps = 3,
                agentEnabled = true,
                supportsLengthContinuation = true,
                lengthContinuationPrompt = "CONTINUE",
                maxTokens = Int.MAX_VALUE
            )
        )
        assertTrue(result.finalText.contains("part one"))
        assertTrue(result.finalText.contains("part two"))
        assertTrue(client.seenMessages[1].last().content.contains("CONTINUE"))
    }

    @Test
    fun toolExecutorExceptionBecomesErrorObservationForNextModelTurn() {
        val call = AgentToolCall("read_file", JSONObject().put("path", "/sdcard/a"), "{}")
        val client = RecordingClient(
            listOf(
                FakeResponse(result = ModelStreamResult(nativeToolCalls = listOf(call))),
                FakeResponse(pieces = listOf("final after error"))
            )
        )
        val result = run(
            client = client,
            executor = RecordingExecutor(failWith = IllegalStateException("boom")),
            config = AgentEngineConfig(
                maxSteps = 3,
                agentEnabled = true,
                supportsNativeToolCalls = true,
                toolTimeoutMs = 5_000,
                maxTokens = Int.MAX_VALUE
            )
        )
        val observation = client.seenMessages[1].last().content
        assertTrue(observation.contains("status=\"error\""))
        assertTrue(observation.contains("boom"))
        assertTrue(result.finalText.contains("final after error"))
    }

    @Test
    fun stepLimitWithSummarizeRequestsSummaryInsteadOfExecutingLastCall() {
        val call = AgentToolCall("read_file", JSONObject().put("path", "/sdcard/a"), "{}")
        val client = RecordingClient(
            listOf(
                FakeResponse(result = ModelStreamResult(nativeToolCalls = listOf(call))),
                FakeResponse(pieces = listOf("done summary"))
            )
        )
        val executor = RecordingExecutor()
        val result = run(
            client = client,
            executor = executor,
            config = AgentEngineConfig(
                maxSteps = 1,
                agentEnabled = true,
                supportsNativeToolCalls = true,
                summarizeOnStepLimit = true,
                stepLimitPrompt = { "STEP_LIMIT_$it" },
                maxTokens = Int.MAX_VALUE
            )
        )
        assertEquals(AgentStopReason.STEP_LIMIT, result.stopReason)
        assertTrue(executor.received.isEmpty())
        assertTrue(result.finalText.contains("done summary"))
        assertTrue(client.seenMessages[1].any { it.content.contains("STEP_LIMIT_1") })
    }

    @Test
    fun tokenBudgetStopsStreamingAndMarksLimit() {
        val client = RecordingClient(
            listOf(
                FakeResponse(pieces = listOf("1234", "5678", "9012"))
            )
        )
        val result = run(
            client = client,
            config = AgentEngineConfig(
                maxSteps = 1,
                agentEnabled = false,
                maxTokens = 2
            )
        )
        assertEquals(AgentStopReason.TOKEN_LIMIT, result.stopReason)
        assertTrue(result.tokensAreApproximate)
        assertFalse(result.finalText.isBlank())
        assertNull(result.stopReason?.takeIf { result.cancelled })
    }
}

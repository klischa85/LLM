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
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentEngineTokenAccountingTest {

    private class FakeClient(
        private val responses: List<Pair<List<String>, ModelStreamResult>>,
        private val clientCapabilities: ModelCapabilities = ModelCapabilities(
            supportsNativeToolCalls = true,
            supportsLengthContinuation = false,
            summarizeOnStepLimit = false
        )
    ) : ModelClient {
        constructor(pieces: List<String>, result: ModelStreamResult) : this(listOf(pieces to result))

        override val id: String = "fake"
        override val capabilities: ModelCapabilities
            get() = clientCapabilities
        private var responseIndex = 0

        override suspend fun stream(
            messages: List<ApiChatMessage>,
            tools: List<ToolDefinition>,
            onToken: (String) -> Unit,
            isCancelled: () -> Boolean,
            maxTokens: Int?
        ): ModelStreamResult {
            val response = responses[responseIndex++]
            response.first.forEach(onToken)
            return response.second
        }
    }

    private val executor = object : AgentToolExecutor {
        override suspend fun executeBatch(
            calls: List<AgentToolCall>,
            reasoningText: String,
            isCancelled: () -> Boolean,
            modelStep: Int,
            tokens: Int?
        ): AgentToolBatchResult = AgentToolBatchResult("")
    }

    private val sink = object : AgentEventSink {
        override fun onLiveText(
            displayText: String,
            totalTokens: Int,
            elapsedSeconds: Float,
            tokensPerSecond: Float
        ) = Unit

        override fun onStatus(message: String) = Unit
    }

    private fun run(
        client: ModelClient,
        agentEnabled: Boolean = false,
        maxSteps: Int = 1,
        supportsNativeToolCalls: Boolean = false,
        initialHistory: List<ApiChatMessage> = listOf(ApiChatMessage("user", "hello"))
    ) = runBlocking {
        AgentEngine.run(
            session = AgentSession(),
            initialHistory = initialHistory,
            modelClient = client,
            toolExecutor = executor,
            config = AgentEngineConfig(
                maxSteps = maxSteps,
                agentEnabled = agentEnabled,
                supportsNativeToolCalls = supportsNativeToolCalls,
                maxTokens = Int.MAX_VALUE
            ),
            isCancelled = { false },
            sink = sink
        )
    }

    @Test
    fun exactUsageReplacesLiveEstimateWithoutDoubleCounting() {
        val result = run(FakeClient(listOf("abcd"), ModelStreamResult(generatedTokenCount = 9)))

        assertEquals(9, result.totalTokens)
        assertFalse(result.tokensAreApproximate)
    }

    @Test
    fun missingUsageRetainsEstimateAndMarksItApproximate() {
        val result = run(FakeClient(listOf("abc", "def"), ModelStreamResult()))

        assertEquals(2, result.totalTokens)
        assertTrue(result.tokensAreApproximate)
    }

    @Test
    fun exactZeroUsageIsNotConfusedWithMissingUsage() {
        val result = run(FakeClient(emptyList(), ModelStreamResult(generatedTokenCount = 0)))

        assertEquals(0, result.totalTokens)
        assertFalse(result.tokensAreApproximate)
    }

    @Test
    fun exactUsageIsSummedAcrossModelSteps() {
        val toolCall = AgentToolCall("read_file", JSONObject(), "{}")
        val client = FakeClient(
            listOf(
                listOf("abcd") to ModelStreamResult(
                    nativeToolCalls = listOf(toolCall),
                    generatedTokenCount = 5
                ),
                listOf("abcdef") to ModelStreamResult(generatedTokenCount = 7)
            )
        )

        val result = run(
            client = client,
            agentEnabled = true,
            maxSteps = 2,
            supportsNativeToolCalls = true
        )

        assertEquals(12, result.totalTokens)
        assertFalse(result.tokensAreApproximate)
    }

    @Test
    fun compactionUsageIsCountedOnce() {
        val client = FakeClient(
            responses = listOf(
                listOf("summary") to ModelStreamResult(generatedTokenCount = 4),
                listOf("abcdef") to ModelStreamResult(generatedTokenCount = 6)
            ),
            clientCapabilities = ModelCapabilities(
                supportsNativeToolCalls = false,
                supportsLengthContinuation = false,
                summarizeOnStepLimit = false,
                contextWindowTokens = 100,
                reservedOutputTokens = 10
            )
        )
        val history = listOf(
            ApiChatMessage("user", "old ".repeat(100)),
            ApiChatMessage("user", "current ".repeat(100))
        )

        val result = run(
            client = client,
            agentEnabled = true,
            maxSteps = 1,
            initialHistory = history
        )

        assertEquals(10, result.totalTokens)
        assertTrue(result.compactionApplied)
        assertFalse(result.tokensAreApproximate)
    }
}

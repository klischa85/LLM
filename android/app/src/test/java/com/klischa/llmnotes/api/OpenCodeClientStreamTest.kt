package com.klischa.llmnotes.api

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class OpenCodeClientStreamTest {

    private data class Request(val method: String, val path: String, val body: String)
    private data class Response(
        val code: Int,
        val body: String,
        val contentType: String = "text/event-stream"
    )

    private class TinyHttpServer(private val handler: (Request) -> Response) : Closeable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val worker = thread(isDaemon = true, name = "tiny-http-test") {
            while (!socket.isClosed) {
                try {
                    socket.accept().use { client -> handle(client) }
                } catch (_: Exception) {
                    if (socket.isClosed) break
                }
            }
        }

        val baseUrl: String get() = "http://127.0.0.1:${socket.localPort}/v1"

        private fun handle(client: Socket) {
            val input = client.getInputStream().buffered()
            val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0 && line.substring(0, idx).trim().equals("Content-Length", ignoreCase = true)) {
                    contentLength = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                }
            }
            val bodyChars = CharArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = reader.read(bodyChars, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            val request = Request(parts.getOrElse(0) { "GET" }, parts.getOrElse(1) { "/" }, String(bodyChars, 0, read))
            val response = handler(request)
            val bytes = response.body.toByteArray(Charsets.UTF_8)
            val headers = buildString {
                append("HTTP/1.1 ${response.code} ${if (response.code in 200..299) "OK" else "Error"}\r\n")
                append("Content-Type: ${response.contentType}\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            client.getOutputStream().apply {
                write(headers.toByteArray(Charsets.UTF_8))
                write(bytes)
                flush()
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private var server: TinyHttpServer? = null

    @After
    fun tearDown() {
        server?.close()
        server = null
    }

    private fun serve(handler: (Request) -> Response): String {
        server?.close()
        val created = TinyHttpServer(handler)
        server = created
        return created.baseUrl
    }

    private fun stream(
        baseUrl: String,
        onToken: (String) -> Unit = {},
        thinkingEnabled: Boolean = true,
        maxTokens: Int? = null,
        tools: List<com.klischa.llmnotes.agent.ToolDefinition> = emptyList()
    ): StreamCompletionResult = OpenCodeClient.streamChatCompletions(
        provider = LLMProviderType.CUSTOM_OPENAI,
        apiKey = "",
        model = "test-model",
        messages = listOf(ApiChatMessage("user", "hello")),
        customBaseUrl = baseUrl,
        thinkingEnabled = thinkingEnabled,
        onToken = onToken,
        isCancelled = { false },
        tools = tools,
        maxTokens = maxTokens
    )

    @Test
    fun exactUsageIsReadAndReasoningStaysWrappedInThinkTags() {
        val base = serve {
            Response(
                200,
                """
                data: {"choices":[{"delta":{"reasoning_content":"internal"}}]}
                data: {"choices":[{"delta":{"content":"answer"}}]}
                data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"completion_tokens":7}}
                data: [DONE]
                """.trimIndent()
            )
        }
        val tokens = mutableListOf<String>()
        val result = stream(base, onToken = { tokens += it })
        assertEquals("<think>\ninternal\n</think>\nanswer", tokens.joinToString(""))
        assertEquals(7, result.generatedTokenCount)
        assertNotNull(result.generatedTokenCount)
        assertEquals("stop", result.finishReason)
        assertEquals(6, result.receivedContentChars)
        assertEquals(8, result.receivedReasoningChars)
    }

    @Test
    fun hiddenReasoningIsNotEmittedToTokensButStillCounted() {
        val base = serve {
            Response(
                200,
                """data: {"choices":[{"delta":{"reasoning_content":"secret","content":"visible"}}]}"""
            )
        }
        val tokens = mutableListOf<String>()
        val result = stream(base, onToken = { tokens += it }, thinkingEnabled = false)
        assertEquals("visible", tokens.joinToString(""))
        assertEquals(6, result.receivedReasoningChars)
        assertEquals(7, result.receivedContentChars)
    }

    @Test
    fun zeroUsagePlaceholderDoesNotEraseVisibleOutput() {
        val base = serve {
            Response(
                200,
                """
                data: {"choices":[{"delta":{"content":"hello"}}]}
                data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"completion_tokens":0}}
                data: [DONE]
                """.trimIndent()
            )
        }
        val result = stream(base)
        assertNull(result.generatedTokenCount)

        val emptyBase = serve {
            Response(
                200,
                """data: {"choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"completion_tokens":0}}"""
            )
        }
        val empty = stream(emptyBase)
        assertEquals(0, empty.generatedTokenCount)
    }

    @Test
    fun nativeToolCallsAreAccumulatedAcrossChunksIncludingJsonObjectArguments() {
        val base = serve {
            Response(
                200,
                """
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"read_file","arguments":"{\"path\":"}}]}}]}
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"/sdcard/a.txt\"}"}}]}}]}
                data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"name":"list_dir","arguments":{"path":"/sdcard"}}}]}}]}
                data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}
                data: [DONE]
                """.trimIndent()
            )
        }
        val result = stream(base)
        assertEquals(2, result.nativeToolCalls.size)
        assertEquals("read_file", result.nativeToolCalls[0].tool)
        assertEquals("/sdcard/a.txt", result.nativeToolCalls[0].args.getString("path"))
        assertEquals("list_dir", result.nativeToolCalls[1].tool)
        assertEquals("/sdcard", result.nativeToolCalls[1].args.getString("path"))
    }

    @Test
    fun streamErrorChunkThrowsWhenNoOutputWasReceivedButPreservesPartialOutput() {
        val errorBase = serve { Response(200, """data: {"error":{"message":"rate limited"}}""") }
        val error = runCatching { stream(errorBase) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message.orEmpty().contains("rate limited"))

        val partialBase = serve {
            Response(
                200,
                """
                data: {"choices":[{"delta":{"content":"partial"}}]}
                data: {"error":{"message":"connection reset"}}
                """.trimIndent()
            )
        }
        val partial = stream(partialBase)
        assertEquals(7, partial.receivedContentChars)
    }

    @Test
    fun unsupportedStreamOptionsFallsBackOnceAndRetriesWithoutIt() {
        val bodies = CopyOnWriteArrayList<String>()
        val base = serve { request ->
            bodies += request.body
            if (request.body.contains("stream_options")) {
                Response(
                    400,
                    """{"error":{"message":"unknown parameter stream_options"}}""",
                    "application/json"
                )
            } else {
                Response(
                    200,
                    """data: {"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}"""
                )
            }
        }
        val tokens = mutableListOf<String>()
        stream(base, onToken = { tokens += it })
        assertEquals(2, bodies.size)
        assertTrue(bodies[0].contains("stream_options"))
        assertFalse(bodies[1].contains("stream_options"))
        assertEquals("ok", tokens.joinToString(""))
    }

    @Test
    fun maxTokensRejectionIsNotSilentlyRetriedWithoutBudget() {
        val bodies = CopyOnWriteArrayList<String>()
        val base = serve { request ->
            bodies += request.body
            Response(
                400,
                """{"error":{"message":"unknown parameter max_tokens"}}""",
                "application/json"
            )
        }
        val error = runCatching { stream(base, maxTokens = 100) }.exceptionOrNull()
        assertNotNull(error)
        assertEquals(1, bodies.size)
    }

    @Test
    fun fetchModelsParsesContextInputAndOutputMetadata() {
        val base = serve {
            Response(
                200,
                """
                {"data":[
                  {"id":"m1","context_length":64000,"limit":{"input":48000,"output":8000}},
                  {"id":"m2","max_output_tokens":4000}
                ]}
                """.trimIndent(),
                "application/json"
            )
        }
        val models = OpenCodeClient.fetchModels(LLMProviderType.CUSTOM_OPENAI, "", base)
        assertTrue(models.contains("m1"))
        assertTrue(models.contains("m2"))
        assertEquals(64_000, OpenCodeClient.contextLimitTokens(LLMProviderType.CUSTOM_OPENAI, "m1", base))
        assertEquals(48_000, OpenCodeClient.inputWindowTokens(LLMProviderType.CUSTOM_OPENAI, "m1", base))
        assertEquals(8_000, OpenCodeClient.outputTokenLimit(LLMProviderType.CUSTOM_OPENAI, "m1", base))
        assertEquals(64_000, OpenCodeClient.contextWindowTokens(LLMProviderType.CUSTOM_OPENAI, "m1", base))
        assertTrue(OpenCodeClient.hasReportedContextWindow(LLMProviderType.CUSTOM_OPENAI, "m1", base))
        assertEquals(4_000, OpenCodeClient.outputTokenLimit(LLMProviderType.CUSTOM_OPENAI, "m2", base))
        assertFalse(OpenCodeClient.hasReportedContextWindow(LLMProviderType.CUSTOM_OPENAI, "m2", base))
    }

    @Test
    fun ensureContextWindowCachesSuccessfulCatalogButRetriesAfterFailure() {
        val base = serve {
            Response(
                200,
                """{"data":[{"id":"m","limit":{"context":128000,"input":120000,"output":16000}}]}""",
                "application/json"
            )
        }
        assertEquals(
            128_000,
            OpenCodeClient.ensureContextWindow(LLMProviderType.CUSTOM_OPENAI, "", "m", base)
        )
        assertEquals(
            128_000,
            OpenCodeClient.ensureContextWindow(LLMProviderType.CUSTOM_OPENAI, "", "m", base)
        )

        val calls = CopyOnWriteArrayList<Int>()
        var failFirst = true
        val flakyBase = serve {
            calls += 1
            if (failFirst) {
                failFirst = false
                Response(500, """{"error":"temporary"}""", "application/json")
            } else {
                Response(
                    200,
                    """{"data":[{"id":"m","limit":{"context":64000,"output":4000}}]}""",
                    "application/json"
                )
            }
        }
        assertNull(OpenCodeClient.ensureContextWindow(LLMProviderType.CUSTOM_OPENAI, "", "m", flakyBase))
        assertEquals(1, calls.size)
        assertEquals(
            64_000,
            OpenCodeClient.ensureContextWindow(LLMProviderType.CUSTOM_OPENAI, "", "m", flakyBase)
        )
        assertEquals(2, calls.size)
    }

    @Test
    fun streamResultPolicyHandlesAnthropicUsageEventsAndZeroPlaceholders() {
        val start = JSONObject("""{"type":"message_start","message":{"usage":{"output_tokens":0}}}""")
        assertNull(StreamResultPolicy.anthropicUsagePayload(start))
        val delta = JSONObject("""{"type":"message_delta","usage":{"output_tokens":9}}""")
        assertNotNull(StreamResultPolicy.anthropicUsagePayload(delta))
        assertEquals(9, StreamResultPolicy.outputTokenCount(StreamResultPolicy.anthropicUsagePayload(delta)))
        assertNull(StreamResultPolicy.outputTokenCount(JSONObject("""{"prompt_tokens":5}""")))
        assertEquals(5, StreamResultPolicy.outputTokenCount(JSONObject("""{"completion_tokens":5}""")))
        assertNull(StreamResultPolicy.normalizeGeneratedTokenCount(0, hasVisibleOutput = true))
        assertEquals(0, StreamResultPolicy.normalizeGeneratedTokenCount(0, hasVisibleOutput = false))
        assertEquals(3, StreamResultPolicy.normalizeGeneratedTokenCount(3, hasVisibleOutput = true))
    }
}

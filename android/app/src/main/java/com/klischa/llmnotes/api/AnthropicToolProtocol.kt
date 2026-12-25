package com.klischa.llmnotes.api

import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.AgentTools
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.agent.ToolDefinition

import org.json.JSONArray
import org.json.JSONObject

/**
 * Converts the app's textual tool protocol to Anthropic Messages API blocks.
 * Native conversion is used only when every assistant tool call has a matching
 * following tool-result message; otherwise the original textual history is kept.
 */
object AnthropicToolProtocol {
    private val TOOL_RESULT_REGEX = Regex(
        "<tool_result\\b([^>]*)>([\\s\\S]*?)</tool_result>",
        RegexOption.IGNORE_CASE
    )
    private val STATUS_REGEX = Regex(
        "status\\s*=\\s*[\"']([^\"']+)[\"']",
        RegexOption.IGNORE_CASE
    )

    private data class PendingCall(
        val id: String,
        val call: AgentToolCall
    )

    private data class ToolResult(
        val output: String,
        val failed: Boolean
    )

    /** Anthropic's tool schema uses input_schema rather than OpenAI parameters. */
    fun toTools(definitions: List<ToolDefinition>): JSONArray {
        val result = JSONArray()
        for (definition in definitions) {
            result.put(
                JSONObject().apply {
                    put("name", definition.name)
                    put("description", definition.description)
                    put("input_schema", definition.parameters)
                }
            )
        }
        return result
    }

    /** Builds role/content messages, including native tool use and results. */
    fun toMessages(
        messages: List<ApiChatMessage>,
        includeImages: Boolean,
        convertToolHistory: Boolean = true
    ): JSONArray {
        val nativeAssistants = mutableMapOf<Int, List<PendingCall>>()
        val nativeResults = mutableMapOf<Int, List<ToolResult>>()
        val nativeResultCalls = mutableMapOf<Int, List<PendingCall>>()

        // Pair calls and results before emitting anything. If a batch is
        // incomplete, leave both messages in the textual protocol instead of
        // sending an assistant tool_use without its required tool_result.
        for (index in messages.indices) {
            if (!convertToolHistory) continue
            val message = messages[index]
            if (message.role != "assistant") continue
            val calls = AgentTools.extractToolCallsDetailed(message.content).calls
            if (calls.isEmpty()) continue
            val resultIndex = index + 1
            val resultMessage = messages.getOrNull(resultIndex) ?: continue
            if (resultMessage.role != "user") continue
            val results = parseToolResults(resultMessage.content)
            if (results.size != calls.size) continue
            val pending = calls.mapIndexed { callIndex, call ->
                PendingCall("toolu_llm_${index}_$callIndex", call)
            }
            nativeAssistants[index] = pending
            nativeResults[resultIndex] = results
            nativeResultCalls[resultIndex] = pending
        }

        val output = JSONArray()
        for (index in messages.indices) {
            val message = messages[index]
            val nativeCalls = nativeAssistants[index]
            val nativeResult = nativeResults[index]
            when {
                nativeCalls != null -> {
                    val blocks = JSONArray()
                    val visibleText = ThoughtParser.parse(
                        message.content,
                        isStreaming = false
                    ).answerText.trim()
                    if (visibleText.isNotBlank()) {
                        blocks.put(textBlock(visibleText))
                    }
                    for (pending in nativeCalls) {
                        blocks.put(
                            JSONObject().apply {
                                put("type", "tool_use")
                                put("id", pending.id)
                                put("name", pending.call.tool)
                                put("input", pending.call.args)
                            }
                        )
                    }
                    output.put(apiMessage("assistant", blocks))
                }

                nativeResult != null -> {
                    val blocks = JSONArray()
                    val results = nativeResults.getValue(index)
                    val pending = nativeResultCalls.getValue(index)
                    for (resultIndex in results.indices) {
                        val result = results[resultIndex]
                        val call = pending.getOrNull(resultIndex) ?: continue
                        val block = JSONObject().apply {
                            put("type", "tool_result")
                            put("tool_use_id", call.id)
                            put("content", result.output)
                            if (result.failed) put("is_error", true)
                        }
                        blocks.put(block)
                    }
                    val remainder = TOOL_RESULT_REGEX.replace(message.content, "").trim()
                    if (remainder.isNotBlank()) {
                        blocks.put(textBlock(remainder))
                    }
                    appendImages(blocks, message, includeImages)
                    if (blocks.length() == 0) blocks.put(textBlock(""))
                    output.put(apiMessage("user", blocks))
                }

                message.role == "assistant" -> {
                    val blocks = JSONArray()
                    if (message.content.isNotEmpty()) blocks.put(textBlock(message.content))
                    if (blocks.length() == 0) blocks.put(textBlock(""))
                    output.put(apiMessage("assistant", blocks))
                }

                else -> {
                    val blocks = JSONArray()
                    appendImages(blocks, message, includeImages)
                    if (message.content.isNotBlank()) blocks.put(textBlock(message.content))
                    if (blocks.length() == 0) blocks.put(textBlock(""))
                    output.put(apiMessage("user", blocks))
                }
            }
        }
        return output
    }

    private fun apiMessage(role: String, content: JSONArray): JSONObject =
        JSONObject().apply {
            put("role", role)
            put("content", content)
        }

    private fun textBlock(text: String): JSONObject = JSONObject().apply {
        put("type", "text")
        put("text", text)
    }

    private fun appendImages(
        blocks: JSONArray,
        message: ApiChatMessage,
        includeImages: Boolean
    ) {
        if (!includeImages) return
        for (image in message.imageDataUrls) {
            val commaIndex = image.indexOf(',')
            if (!image.startsWith("data:") || commaIndex == -1) continue
            val header = image.substring(5, commaIndex)
            val mediaType = header.substringBefore(';').ifBlank { "image/jpeg" }
            val data = image.substring(commaIndex + 1)
            blocks.put(
                JSONObject().apply {
                    put("type", "image")
                    put(
                        "source",
                        JSONObject().apply {
                            put("type", "base64")
                            put("media_type", mediaType)
                            put("data", data)
                        }
                    )
                }
            )
        }
    }

    private fun parseToolResults(content: String): List<ToolResult> {
        val results = mutableListOf<ToolResult>()
        for (match in TOOL_RESULT_REGEX.findAll(content)) {
            val status = STATUS_REGEX.find(match.groupValues[1])
                ?.groupValues
                ?.getOrNull(1)
                .orEmpty()
            results.add(
                ToolResult(
                    output = match.groupValues[2],
                    failed = status.equals("error", ignoreCase = true) ||
                        status.equals("denied", ignoreCase = true)
                )
            )
        }
        return results
    }
}

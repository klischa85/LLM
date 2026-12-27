package com.klischa.llmnotes.agent

import android.util.Log
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.llm.ModelClient

/** Результат попытки сжать старую историю без потери текущего шага. */
data class CompactionResult(
    val history: List<ApiChatMessage>,
    val tokensUsed: Int = 0,
    val compacted: Boolean = false,
    val cancelled: Boolean = false
)

/**
 * Суммаризация старой истории через тот же [ModelClient], но без инструментов.
 * Системный промпт и последнее сообщение остаются на месте; предыдущая сводка
 * включается в следующий transcript и заменяется, а не накапливается.
 */
object Compactor {
    private const val TAG = "Compactor"
    const val SUMMARY_START = "<context_summary>"
    const val SUMMARY_END = "</context_summary>"

    // В точках компакции последнее сообщение — текущий user/observation.
    // Всё остальное уходит в summary, что максимально освобождает бюджет.
    private const val RECENT_MESSAGES = 1
    private const val MIN_TRANSCRIPT_CHARS = 4_000
    private const val MAX_TRANSCRIPT_CHARS = 24_000
    private const val MIN_SUMMARY_CHARS = 1_000
    private const val MAX_SUMMARY_CHARS = 6_000
    /** OpenCode uses this only to size a compaction request when metadata is unknown. */
    private const val UNKNOWN_WINDOW_TOKENS = 200_000

    suspend fun compact(
        messages: List<ApiChatMessage>,
        modelClient: ModelClient,
        isCancelled: () -> Boolean,
        /** Возвращает false, когда внешний budget токенов исчерпан. */
        acceptToken: (String) -> Boolean = { true },
        /** Null keeps the legacy fixed-tail behavior for local/subagent runs. */
        openCodeLimits: OpenCodeLimits? = null,
    ): CompactionResult {
        val systemMessages = messages.filter { it.role == "system" }
        val conversation = messages.filter { it.role != "system" }
        val previousSummary = systemMessages.firstNotNullOfOrNull { extractSummary(it.content) }
        val recentMessages = if (openCodeLimits != null) {
            OpenCodeLimits.recentMessagesForCompaction(
                messages = conversation,
                keepTokens = openCodeLimits.keepTokens,
                hasPreviousSummary = previousSummary != null,
            )
        } else {
            conversation.takeLast(RECENT_MESSAGES)
        }
        val oldMessages = if (recentMessages.isEmpty()) {
            conversation
        } else {
            conversation.dropLast(recentMessages.size)
        }
        // With a previous summary, the complete recent tail can fit while the
        // summary itself still needs replacing. In that case oldMessages is empty,
        // but buildTranscript still has the previous summary to summarize.
        val hasPreviousSummaryToCompact = openCodeLimits != null && previousSummary != null
        if (conversation.isEmpty() || (oldMessages.isEmpty() && !hasPreviousSummaryToCompact) || isCancelled()) {
            return CompactionResult(messages, cancelled = isCancelled())
        }

        val capabilities = modelClient.capabilities
        val contextWindow = if (openCodeLimits != null) {
            // Unknown windows never auto-trigger in AgentEngine. When a manual or
            // overflow compaction is requested anyway, OpenCode sizes against 200k.
            capabilities.compactionWindowTokens ?: UNKNOWN_WINDOW_TOKENS
        } else {
            capabilities.contextWindowTokens
        }
        val usableTokens = if (openCodeLimits != null) {
            OpenCodeLimits.compactionCeiling(contextWindow, openCodeLimits)
                ?: (contextWindow.toLong() - OpenCodeLimits.defaultReserve(contextWindow, openCodeLimits))
                .coerceAtLeast(1L)
        } else {
            (contextWindow.toLong() - capabilities.reservedOutputTokens).coerceAtLeast(1L)
        }
        val transcriptMaxChars = if (openCodeLimits != null) {
            // Three chars per estimated token leaves room for the summary
            // prompt and provider overhead instead of imposing the legacy 24k
            // character ceiling on large cloud windows.
            (usableTokens * 3L)
                .coerceIn(
                    MIN_TRANSCRIPT_CHARS.toLong(),
                    (OpenCodeLimits.OUTPUT_TOKEN_MAX.toLong() * 4L),
                )
                .toInt()
        } else {
            (usableTokens * 2L)
                .coerceIn(MIN_TRANSCRIPT_CHARS.toLong(), MAX_TRANSCRIPT_CHARS.toLong())
                .toInt()
        }
        val legacySummaryMaxChars = usableTokens.coerceIn(
            MIN_SUMMARY_CHARS.toLong(),
            MAX_SUMMARY_CHARS.toLong(),
        ).toInt()
        val transcript = buildTranscript(
            oldMessages = oldMessages,
            previousSummary = previousSummary,
            maxChars = transcriptMaxChars,
            preserveMessageContent = openCodeLimits != null,
        )
        val summaryMessages = listOf(
            ApiChatMessage(
                role = "system",
                content = "Ты — компактор контекста агента. Сожми историю в краткую сводку " +
                    "на русском языке: цель, ограничения, важные результаты и следующие шаги. " +
                    "Не выполняй действия и не выдумывай факты, отсутствующие в истории."
            ),
            ApiChatMessage(
                role = "user",
                content = "Сожми следующую историю для продолжения работы агента:\n\n$transcript"
            )
        )
        val summaryBuilder = StringBuilder()
        val summaryTokens = GeneratedTokenCounter()
        var tokensUsed = 0
        var generatedSummary: String? = null
        val maxTokens = openCodeLimits?.let {
            OpenCodeLimits.summaryOutputTokenLimit(
                contextWindowTokens = capabilities.contextLimitTokens,
                outputTokens = capabilities.contextOutputTokens,
                estimatedInputTokens = ContextBuilder.estimateRequestTokens(summaryMessages, emptyList()),
                budgetTokens = usableTokens,
            )
        }
        val summaryMaxChars = if (maxTokens != null) {
            // The output limit is in tokens; the existing summary cap is in
            // characters. Use the same approximate chars/token ratio without
            // reintroducing the legacy 6k ceiling for V2.
            maxTokens.coerceAtMost(Int.MAX_VALUE / 4) * 4
        } else {
            legacySummaryMaxChars
        }

        try {
            val streamResult = modelClient.stream(
                messages = summaryMessages,
                tools = emptyList(),
                onToken = { piece ->
                    if (!isCancelled() && acceptToken(piece)) {
                        summaryTokens.add(piece)
                        tokensUsed = summaryTokens.value
                        summaryBuilder.append(piece)
                    }
                },
                isCancelled = isCancelled,
                maxTokens = maxTokens,
            )
            streamResult.generatedTokenCount?.let { exactCount ->
                summaryTokens.reconcile(exactCount, isExact = true)
                tokensUsed = summaryTokens.value
            }
            if (!isCancelled()) {
                val cleaned = ThoughtParser.cleanStopTokens(summaryBuilder.toString())
                val parsed = ThoughtParser.parse(cleaned, isStreaming = false)
                generatedSummary = parsed.answerText.ifBlank { cleaned }.trim()
                    .takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            if (isCancelled()) {
                return CompactionResult(messages, tokensUsed, cancelled = true)
            }
            Log.w(TAG, "Модельный summary не удался; используется детерминированный fallback", e)
        }

        if (isCancelled()) {
            return CompactionResult(messages, tokensUsed, cancelled = true)
        }

        val summary = generatedSummary?.take(summaryMaxChars)
            ?.ifBlank { null }
            ?: fallbackSummary(transcript, summaryMaxChars)
        val summaryBlock = "$SUMMARY_START\n$summary\n$SUMMARY_END"
        val baseSystemMessages = systemMessages.map { message ->
            message.copy(content = stripSummary(message.content).trimEnd())
        }
        val newSystemMessages = if (baseSystemMessages.isEmpty()) {
            listOf(ApiChatMessage("system", summaryBlock))
        } else {
            baseSystemMessages.mapIndexed { index, message ->
                if (index == 0) {
                    message.copy(
                        content = listOf(message.content, summaryBlock)
                            .filter { it.isNotBlank() }
                            .joinToString("\n\n")
                    )
                } else {
                    message
                }
            }
        }

        return CompactionResult(
            history = newSystemMessages + recentMessages,
            tokensUsed = tokensUsed,
            compacted = true
        )
    }

    /**
     * Rebuilds a persisted checkpoint with the current system prompt. Old system
     * instructions are intentionally not replayed; only their compaction summaries
     * and the retained conversation are carried forward.
     */
    fun restoreHistory(
        checkpoint: List<ApiChatMessage>,
        systemPrompt: String,
    ): List<ApiChatMessage> {
        val summaries = checkpoint
            .filter { it.role == "system" }
            .mapNotNull { extractSummary(it.content) }
            .filter { it.isNotBlank() }
        val summaryBlock = summaries.joinToString("\n\n") { summary ->
            "$SUMMARY_START\n$summary\n$SUMMARY_END"
        }
        val currentSystem = listOf(systemPrompt.trim(), summaryBlock)
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val restored = ArrayList<ApiChatMessage>(checkpoint.size + 1)
        if (currentSystem.isNotBlank()) {
            restored.add(ApiChatMessage("system", currentSystem))
        }
        restored.addAll(checkpoint.filter { it.role != "system" })
        return restored
    }

    private fun buildTranscript(
        oldMessages: List<ApiChatMessage>,
        previousSummary: String?,
        maxChars: Int,
        preserveMessageContent: Boolean = false,
    ): String {
        val transcript = buildString {
            if (!previousSummary.isNullOrBlank()) {
                append("Предыдущая сводка:\n")
                append(previousSummary)
                append("\n\n")
            }
            for (message in oldMessages) {
                append(message.role).append(":\n")
                // Images are not copied into the summary: base64 would only eat
                // the budget. V2 keeps message text intact until the transcript
                // budget is applied; legacy keeps its 4k per-message cap.
                append(
                    if (preserveMessageContent) message.content
                    else ContextBuilder.truncateText(message.content, 4_000)
                )
                append("\n\n")
            }
        }
        if (transcript.length <= maxChars) return transcript
        val omitted = transcript.length - maxChars
        return "…(ранняя часть истории опущена: $omitted символов)…\n" +
            transcript.takeLast(maxChars)
    }

    private fun fallbackSummary(transcript: String, maxChars: Int): String {
        // transcript уже содержит предыдущую сводку, поэтому дублировать её не нужно.
        return ("Сокращённый фрагмент истории:\n" + transcript).take(maxChars)
    }

    private fun extractSummary(content: String): String? {
        val start = content.indexOf(SUMMARY_START)
        if (start < 0) return null
        val bodyStart = start + SUMMARY_START.length
        val end = content.indexOf(SUMMARY_END, bodyStart)
        if (end < 0) return null
        return content.substring(bodyStart, end).trim().ifBlank { null }
    }

    private fun stripSummary(content: String): String {
        val start = content.indexOf(SUMMARY_START)
        if (start < 0) return content
        val bodyStart = start + SUMMARY_START.length
        val end = content.indexOf(SUMMARY_END, bodyStart)
        if (end < 0) return content
        return content.replaceRange(start, end + SUMMARY_END.length, "")
    }
}

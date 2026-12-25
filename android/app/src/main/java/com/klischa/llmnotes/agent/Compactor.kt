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

    suspend fun compact(
        messages: List<ApiChatMessage>,
        modelClient: ModelClient,
        isCancelled: () -> Boolean,
        /** Возвращает false, когда внешний budget токенов исчерпан. */
        acceptToken: (String) -> Boolean = { true }
    ): CompactionResult {
        val systemMessages = messages.filter { it.role == "system" }
        val conversation = messages.filter { it.role != "system" }
        if (conversation.size <= RECENT_MESSAGES || isCancelled()) {
            return CompactionResult(messages, cancelled = isCancelled())
        }

        val oldMessages = conversation.dropLast(RECENT_MESSAGES)
        val recentMessages = conversation.takeLast(RECENT_MESSAGES)
        val previousSummary = systemMessages.firstNotNullOfOrNull { extractSummary(it.content) }
        val usableTokens = (
            modelClient.capabilities.contextWindowTokens -
                modelClient.capabilities.reservedOutputTokens
            ).coerceAtLeast(1)
        val transcriptMaxChars = (usableTokens * 2L)
            .coerceIn(MIN_TRANSCRIPT_CHARS.toLong(), MAX_TRANSCRIPT_CHARS.toLong())
            .toInt()
        val summaryMaxChars = usableTokens.coerceIn(MIN_SUMMARY_CHARS, MAX_SUMMARY_CHARS)
        val transcript = buildTranscript(oldMessages, previousSummary, transcriptMaxChars)
        val summaryBuilder = StringBuilder()
        var tokensUsed = 0
        var generatedSummary: String? = null

        try {
            modelClient.stream(
                messages = listOf(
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
                ),
                tools = emptyList(),
                onToken = { piece ->
                    if (!isCancelled() && acceptToken(piece)) {
                        tokensUsed++
                        summaryBuilder.append(piece)
                    }
                },
                isCancelled = isCancelled
            )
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

    private fun buildTranscript(
        oldMessages: List<ApiChatMessage>,
        previousSummary: String?,
        maxChars: Int
    ): String {
        val transcript = buildString {
            if (!previousSummary.isNullOrBlank()) {
                append("Предыдущая сводка:\n")
                append(previousSummary)
                append("\n\n")
            }
            for (message in oldMessages) {
                append(message.role).append(":\n")
                // Изображения в summary не переносим: base64 только съел бы бюджет.
                append(ContextBuilder.truncateText(message.content, 4_000))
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

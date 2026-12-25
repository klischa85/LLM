package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentStepLog
import com.klischa.llmnotes.api.ApiChatMessage

/**
 * OpenCode V2 limits used by the cloud primary agent.
 * Reference behavior: published OpenCode v2.6.7 schema/runner.
 *
 * This is deliberately a small policy object, rather than provider-specific
 * conditionals in the agent loop. `steps = null` means that OpenCode has no
 * configured step limit (the V2 schema field is optional).
 */
data class OpenCodeLimits(
    val steps: Int? = null,
    val compactionAuto: Boolean = true,
    val keepTokens: Int = DEFAULT_KEEP_TOKENS,
    /** Optional explicit buffer as a percentage, e.g. 20.0 for 20%. */
    val bufferPercent: Double? = null,
    /** Optional explicit buffer in tokens. */
    val bufferTokens: Long? = null,
    val bufferMinTokens: Int = DEFAULT_BUFFER_MIN_TOKENS,
    val reserveShare: Double = DEFAULT_RESERVE_SHARE,
    val toolOutputMaxLines: Int = DEFAULT_TOOL_OUTPUT_MAX_LINES,
    val toolOutputMaxBytes: Int = DEFAULT_TOOL_OUTPUT_MAX_BYTES,
) {
    init {
        require(steps == null || steps > 0) { "steps must be positive when configured" }
        require(keepTokens >= 0) { "keepTokens must be non-negative" }
        require(bufferMinTokens >= 0) { "bufferMinTokens must be non-negative" }
        require(reserveShare in 0.0..1.0) { "reserveShare must be between 0 and 1" }
        require(bufferPercent == null || (bufferPercent >= 1.0 && bufferPercent < 100.0)) {
            "bufferPercent must be at least 1 and less than 100"
        }
        require(bufferTokens == null || bufferTokens >= 0) {
            "bufferTokens must be non-negative"
        }
        require(toolOutputMaxLines > 0) { "toolOutputMaxLines must be positive" }
        require(toolOutputMaxBytes > 0) { "toolOutputMaxBytes must be positive" }
    }

    companion object {
        val DEFAULT = OpenCodeLimits()

        const val DEFAULT_KEEP_TOKENS = 15_000
        const val DEFAULT_BUFFER_MIN_TOKENS = 16_000
        const val DEFAULT_RESERVE_SHARE = 0.15
        const val DEFAULT_TOOL_OUTPUT_MAX_LINES = 2_000
        const val DEFAULT_TOOL_OUTPUT_MAX_BYTES = 50 * 1_024

        const val OUTPUT_TOKEN_FALLBACK = 32_000
        const val SUMMARY_OUTPUT_FLOOR = 32_000
        const val OUTPUT_TOKEN_MAX = 256_000
        const val OUTPUT_TOKEN_MIN = 1_024
        const val ESTIMATE_ERROR = 0.15
        const val WINDOW_HEADROOM = 0.01
        const val LAST_STEP_PROMPT =
            "This is your last step: tools won't run. Reply with what you did, what's left, and what to do next."

        /**
         * OpenCode V2 calculateCeiling. A null result represents an unknown
         * window (infinite ceiling), so automatic compaction remains disabled.
         */
        fun compactionCeiling(
            windowTokens: Int?,
            limits: OpenCodeLimits = DEFAULT,
        ): Long? {
            if (windowTokens == null || windowTokens <= 0) return null
            val window = windowTokens.toLong()
            val tokenBuffer = limits.bufferTokens
            val percentBuffer = limits.bufferPercent
            val customBuffer = when {
                tokenBuffer != null -> tokenBuffer
                percentBuffer != null -> Math.round(window.toDouble() * percentBuffer / 100.0)
                else -> null
            }
            val reserve = if (customBuffer != null && customBuffer < window) {
                customBuffer
            } else {
                defaultReserve(windowTokens, limits)
            }
            return (window - reserve).coerceAtLeast(0L)
        }

        /** The default room reserved for a reply and for compaction. */
        fun defaultReserve(windowTokens: Int, limits: OpenCodeLimits = DEFAULT): Long {
            if (windowTokens <= 0) return 0L
            val window = windowTokens.toLong()
            val share = (window.toDouble() * limits.reserveShare).toLong()
            val minimum = if (window >= 2L * limits.bufferMinTokens.toLong()) {
                limits.bufferMinTokens.toLong()
            } else {
                0L
            }
            return maxOf(share, minimum)
        }

        /** True only for a configured V2 boundary; an unset steps field never adds a last-step gate. */
        fun isLastStep(step: Int, configuredSteps: Int?): Boolean =
            configuredSteps != null && step >= configuredSteps

        fun shouldCompact(
            estimatedTokens: Long,
            windowTokens: Int?,
            limits: OpenCodeLimits = DEFAULT,
        ): Boolean {
            if (!limits.compactionAuto) return false
            val ceiling = compactionCeiling(windowTokens, limits) ?: return false
            // OpenCode triggers at the ceiling, not only after exceeding it.
            return estimatedTokens >= ceiling
        }

        /** Textual tool history retained when rebuilding a previous chat turn. */
        fun historyContent(answerText: String, steps: List<AgentStepLog>): String {
            val toolSteps = steps.filter { it.tool != "model" }
            if (toolSteps.isEmpty()) return answerText.trim()
            return buildString {
                if (answerText.isNotBlank()) append(answerText.trim())
                for (step in toolSteps) {
                    if (isNotEmpty()) append("\n\n")
                    val tool = step.tool.replace("\"", "'")
                    val status = step.status.replace("\"", "'")
                    append("<tool_result tool=\"").append(tool).append("\" status=\"")
                        .append(status).append("\">\n")
                    if (step.summary.isNotBlank()) append(step.summary).append('\n')
                    if (step.argsPreview.isNotBlank()) {
                        append("Аргументы: ").append(step.argsPreview).append('\n')
                    }
                    if (step.output.isNotBlank()) append(step.output)
                    append("\n</tool_result>")
                }
            }
        }

        /**
         * Keeps the newest whole messages that fit in the approximate token budget.
         * The caller must summarize older messages before discarding them; this
         * function does not silently drop an entire fitting conversation.
         */
        fun recentMessages(
            messages: List<ApiChatMessage>,
            keepTokens: Int,
        ): List<ApiChatMessage> {
            if (keepTokens <= 0 || messages.isEmpty()) return emptyList()
            val result = ArrayList<ApiChatMessage>(messages.size)
            var used = 0L
            for (index in messages.indices.reversed()) {
                val message = messages[index]
                // One extra token per message covers separators and rounding,
                // matching OpenCode's recent-text accounting.
                val cost = ContextBuilder.estimateOpenCodeMessageTokens(message) + 1L
                if (used + cost > keepTokens.toLong()) break
                result.add(0, message)
                used += cost
            }
            return result
        }

        /**
         * Selects the tail retained beside a compaction summary. If everything
         * fits, OpenCode keeps only the latest exchange instead of duplicating
         * the complete conversation next to its summary.
         */
        fun recentMessagesForCompaction(
            messages: List<ApiChatMessage>,
            keepTokens: Int,
            hasPreviousSummary: Boolean = false,
        ): List<ApiChatMessage> {
            if (messages.isEmpty() || keepTokens <= 0) return emptyList()
            val tail = recentMessages(messages, keepTokens)
            if (tail.size < messages.size) return tail

            val latestInput = messages.indexOfLast { it.role == "user" }
            val start = when {
                latestInput > 0 -> latestInput
                hasPreviousSummary -> 0
                else -> messages.size
            }
            return messages.drop(start)
        }

        /**
         * OpenCode V2 outputLimit. The catalog output is capped at 256k, with a
         * 32k fallback; when prompt usage is known, it is fitted to the room left.
         */
        fun outputTokenLimit(
            contextWindowTokens: Int?,
            outputTokens: Int?,
            estimatedInputTokens: Long?,
            measuredInputTokens: Long = 0L,
            headroom: Double = 0.0,
        ): Int {
            val requested = (if (outputTokens != null && outputTokens > 0) outputTokens else OUTPUT_TOKEN_FALLBACK)
                .coerceAtMost(OUTPUT_TOKEN_MAX)
            val context = contextWindowTokens
            val estimated = estimatedInputTokens
            if (estimated == null || context == null || context <= 0) return requested
            val available = Math.floor(context.toDouble() * (1.0 - headroom)).toLong()
            val measured = measuredInputTokens.coerceAtLeast(0L)
            val estimatedWithMargin = Math.ceil(
                estimated.coerceAtLeast(0L).toDouble() * (1.0 + ESTIMATE_ERROR)
            ).toLong().coerceAtLeast(0L)
            // Saturate at zero instead of overflowing when measured + estimated
            // exceeds Long.MAX_VALUE. Any non-positive room still produces the
            // same fitting minimum as OpenCode's outputLimit.
            val room = if (measured >= available) {
                0L
            } else {
                val afterMeasured = available - measured
                if (estimatedWithMargin >= afterMeasured) 0L else afterMeasured - estimatedWithMargin
            }
            return minOf(requested, maxOf(OUTPUT_TOKEN_MIN.toLong(), room).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }

        /**
         * OpenCode's compaction [fitOutput] floor, without the primary 1% headroom.
         * `budgetTokens` is the measured prompt size used to prepare the compaction
         * request. It caps the initial request just as OpenCode's `current` maxTokens
         * does; the estimate margin must not take the summary below its floor.
         */
        fun summaryOutputTokenLimit(
            contextWindowTokens: Int?,
            outputTokens: Int?,
            estimatedInputTokens: Long,
            measuredInputTokens: Long = 0L,
            budgetTokens: Long? = null,
        ): Int {
            val requested = (if (outputTokens != null && outputTokens > 0) outputTokens else OUTPUT_TOKEN_FALLBACK)
                .coerceAtMost(OUTPUT_TOKEN_MAX)
            val estimated = estimatedInputTokens.coerceAtLeast(0L)
            val measured = measuredInputTokens.coerceAtLeast(0L)
            val current = if (budgetTokens == null) {
                requested
            } else {
                outputTokenLimit(
                    contextWindowTokens = contextWindowTokens,
                    outputTokens = outputTokens,
                    estimatedInputTokens = 0L,
                    measuredInputTokens = budgetTokens.coerceAtLeast(0L),
                    headroom = 0.0,
                )
            }
            val regular = outputTokenLimit(
                contextWindowTokens = contextWindowTokens,
                outputTokens = outputTokens,
                estimatedInputTokens = estimated,
                measuredInputTokens = measured,
                headroom = 0.0,
            )
            val totalInput = if (Long.MAX_VALUE - measured < estimated) {
                Long.MAX_VALUE
            } else {
                measured + estimated
            }
            val roomWithoutEstimateMargin = outputTokenLimit(
                contextWindowTokens = contextWindowTokens,
                outputTokens = outputTokens,
                estimatedInputTokens = 0L,
                measuredInputTokens = totalInput,
                headroom = 0.0,
            )
            val floor = minOf(SUMMARY_OUTPUT_FLOOR, roomWithoutEstimateMargin)
            return minOf(current, maxOf(regular, floor))
        }

        /**
         * Keeps the beginning and end of a tool result, like OpenCode's head/tail
         * truncation. Both sides are bounded by UTF-8 bytes and by half the line
         * budget; the note is inline so it does not add another tool result.
         */
        fun truncateToolOutput(
            text: String,
            maxLines: Int = DEFAULT_TOOL_OUTPUT_MAX_LINES,
            maxBytes: Int = DEFAULT_TOOL_OUTPUT_MAX_BYTES,
            retentionPath: String? = null,
        ): String {
            require(maxLines > 0) { "maxLines must be positive" }
            require(maxBytes > 0) { "maxBytes must be positive" }
            val totalLines = lineCount(text)
            val totalBytes = utf8Size(text)
            if (totalLines <= maxLines && totalBytes <= maxBytes) return text

            val lines = text.split("\n").let {
                if (text.endsWith("\n")) it.dropLast(1) else it
            }
            val placeholder = " …[OpenCode: truncated]… "
            var contentBudget = (maxBytes - utf8Size(placeholder)).coerceAtLeast(0)

            // The note depends on the actual head/tail cut, so measure it and
            // reduce the content budget if the detailed note needs more room.
            for (attempt in 0 until 6) {
                val headBudget = contentBudget / 2
                val tailBudget = contentBudget - headBudget
                val head: String
                val tail: String
                if (totalLines <= maxLines) {
                    // Byte-only truncation must not select the same lines on
                    // both sides when the whole text has few lines.
                    head = takeUtf8Prefix(text, headBudget)
                    tail = takeUtf8Suffix(text, tailBudget)
                } else {
                    val headLineCount = maxLines / 2 + maxLines % 2
                    val tailLineCount = maxLines / 2
                    val headLines = lines.take(headLineCount).joinToString("\n")
                    val tailLines = if (tailLineCount == 0) {
                        ""
                    } else {
                        lines.takeLast(tailLineCount).joinToString("\n")
                    }
                    head = takeUtf8Prefix(headLines, headBudget)
                    tail = takeUtf8Suffix(tailLines, tailBudget)
                }
                val cutBytes = (totalBytes.toLong() - utf8Size(head) - utf8Size(tail))
                    .coerceIn(0L, Int.MAX_VALUE.toLong())
                    .toInt()
                val note = cutNote(totalLines, head, tail, cutBytes, retentionPath)
                val candidate = head + note + tail
                val candidateBytes = utf8Size(candidate)
                if (candidateBytes <= maxBytes) return candidate
                if (contentBudget == 0) break
                val excess = candidateBytes.toLong() - maxBytes
                contentBudget = (contentBudget.toLong() - excess)
                    .coerceIn(0L, Int.MAX_VALUE.toLong())
                    .toInt()
            }

            // A very long retention path or tiny custom limit can make even the
            // detailed note impossible. Preserve a bounded, useful excerpt with
            // the short note rather than returning an over-budget result.
            if (utf8Size(placeholder) >= maxBytes) return takeUtf8Prefix(text, maxBytes)
            val fallbackContent = maxBytes - utf8Size(placeholder)
            val fallbackHead = fallbackContent / 2
            return takeUtf8Prefix(text, fallbackHead) + placeholder +
                takeUtf8Suffix(text, fallbackContent - fallbackHead)
        }

        private fun cutNote(
            totalLines: Int,
            head: String,
            tail: String,
            cutBytes: Int,
            retentionPath: String?,
        ): String {
            val first = if (head.isEmpty()) 1 else newlineCount(head) + 1
            val endCutsLine = tail.isNotEmpty() && !tail.endsWith("\n")
            val endLines = newlineCount(tail) + if (endCutsLine) 1 else 0
            val last = (totalLines - endLines + if (endCutsLine) 1 else 0).coerceAtLeast(first)
            val partly = (head.isNotEmpty() && !head.endsWith("\n")) || endCutsLine
            val range = if (first == last) "line $first" else "lines $first-$last"
            val saved = if (retentionPath.isNullOrBlank()) {
                ""
            } else {
                "; full output saved to $retentionPath"
            }
            return " …[OpenCode: truncated; ${if (partly) "part of " else ""}$range " +
                "of $totalLines cut (${formatSize(cutBytes)})$saved]… "
        }

        private fun newlineCount(text: String): Int = text.count { it == '\n' }

        private fun formatSize(bytes: Int): String {
            if (bytes < 1_024) return if (bytes == 1) "1 byte" else "$bytes bytes"
            val kb = bytes / 1_024.0
            return if (kb > 1_024.0) {
                String.format(java.util.Locale.US, "%.1f MB", kb / 1_024.0)
            } else {
                "${Math.round(kb)} KB"
            }
        }

        /** UTF-8-safe prefix for trace previews and other non-model text fields. */
        fun utf8Prefix(text: String, maxBytes: Int): String = takeUtf8Prefix(text, maxBytes)

        private fun lineCount(text: String): Int {
            if (text.isEmpty()) return 0
            var count = 1
            var index = text.indexOf('\n')
            while (index >= 0 && index < text.length - 1) {
                count++
                index = text.indexOf('\n', index + 1)
            }
            return count
        }

        private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

        private fun takeUtf8Prefix(text: String, maxBytes: Int): String {
            if (maxBytes <= 0) return ""
            if (utf8Size(text) <= maxBytes) return text
            var end = 0
            var used = 0
            while (end < text.length) {
                val codePoint = Character.codePointAt(text, end)
                val charCount = Character.charCount(codePoint)
                val size = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
                if (used + size > maxBytes) break
                used += size
                end += charCount
            }
            return text.substring(0, end)
        }

        private fun takeUtf8Suffix(text: String, maxBytes: Int): String {
            if (maxBytes <= 0) return ""
            if (utf8Size(text) <= maxBytes) return text
            var start = text.length
            var used = 0
            while (start > 0) {
                val codePoint = Character.codePointBefore(text, start)
                val charCount = Character.charCount(codePoint)
                val size = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
                if (used + size > maxBytes) break
                used += size
                start -= charCount
            }
            return text.substring(start)
        }
    }
}

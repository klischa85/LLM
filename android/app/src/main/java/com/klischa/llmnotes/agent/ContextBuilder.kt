package com.klischa.llmnotes.agent

import com.klischa.llmnotes.api.ApiChatMessage

/**
 * Бюджет контекста и безопасное сокращение наблюдений (Этап 4).
 *
 * Точный токенизатор провайдера здесь не требуется: для планирования используется
 * консервативная эвристика chars/4. Изображения учитываются по размеру data URL.
 * Legacy estimateTokens также добавляет служебный overhead каждого message;
 * estimateRequestTokens отдельно следует estimatePrompt без этого overhead.
 */
object ContextBuilder {
    const val CHARS_PER_TOKEN: Int = 4
    const val DEFAULT_TOOL_RESULT_MAX_CHARS: Int = 8_000
    const val TRUNCATION_NOTE: String =
        "\n...[обрезано, дочитай через read_file offset]..."

    private val TOOL_RESULT_REGEX = Regex(
        "(<tool_result\\b[^>]*>)([\\s\\S]*?)(</tool_result>)",
        RegexOption.IGNORE_CASE
    )

    /** Примерное число токенов в истории, включая служебные поля сообщений. */
    fun estimateTokens(messages: List<ApiChatMessage>): Long {
        var total = 0L
        for (message in messages) {
            val textChars = message.content.length.toLong()
            val imageChars = message.imageDataUrls.sumOf { it.length.toLong() }
            total += (textChars + imageChars + (CHARS_PER_TOKEN - 1)) / CHARS_PER_TOKEN
            total += 4L // role, separators и JSON-обёртка
        }
        return total
    }

    /**
     * OpenCode's text estimate: four UTF-16 code units per token, rounded to the
     * nearest token. This is intentionally separate from the legacy conservative
     * estimate above, which also includes message overhead.
     */
    fun estimateOpenCodeTextTokens(text: String): Long =
        estimateTextTokens(text.length.toLong())

    /** Estimates tokens from a UTF-16 code-unit count without rebuilding the text. */
    fun estimateTextTokens(charCount: Long): Long =
        Math.round(charCount.coerceAtLeast(0L).toDouble() / CHARS_PER_TOKEN)
            .coerceAtLeast(0L)

    /** Estimate one simplified provider message, including OpenCode's media allowances. */
    fun estimateOpenCodeMessageTokens(message: ApiChatMessage): Long {
        var total = estimateOpenCodeTextTokens(message.content)
        for (image in message.imageDataUrls) {
            total += estimateOpenCodeMediaTokens(image)
        }
        return total
    }

    private fun estimateOpenCodeMediaTokens(dataUrl: String): Long {
        val header = dataUrl.substringBefore(',')
        val mime = if (header.startsWith("data:")) {
            header.removePrefix("data:").substringBefore(';').lowercase()
        } else {
            ""
        }
        val base64Length = if (dataUrl.startsWith("data:") && dataUrl.contains(',')) {
            dataUrl.substringAfter(',').length.toLong()
        } else {
            dataUrl.length.toLong()
        }
        return when {
            mime.startsWith("image/") -> 1_500L
            mime == "application/pdf" -> 2_000L
            mime.startsWith("video/") -> maxOf(
                1_500L,
                Math.ceil(base64Length.toDouble() / 500.0).toLong(),
            )
            mime.startsWith("audio/") -> Math.ceil(base64Length.toDouble() / 650.0).toLong()
            else -> 0L
        }
    }

    /**
     * Approximate request size using OpenCode's part-level estimator. Native tool
     * schemas are included; unlike the legacy estimator there is no artificial
     * per-message overhead.
     */
    fun estimateRequestTokens(
        messages: List<ApiChatMessage>,
        tools: List<ToolDefinition>,
    ): Long {
        var total = 0L
        for (message in messages) {
            total += estimateOpenCodeMessageTokens(message)
        }
        for (tool in tools) {
            total += estimateOpenCodeTextTokens(
                tool.name + tool.description + tool.parameters.toString(),
            )
        }
        return total
    }

    /**
     * true, когда занято более 70% доступного под промпт бюджета.
     * `reservedOutputTokens` зарезервирован под генерацию ответа; summary не учитывается
     * как часть исходной истории.
     */
    fun shouldCompact(
        messages: List<ApiChatMessage>,
        contextWindowTokens: Int,
        reservedOutputTokens: Int
    ): Boolean {
        val usableTokens = (contextWindowTokens - reservedOutputTokens).coerceAtLeast(1)
        val threshold = (usableTokens.toLong() * 70L / 100L).coerceAtLeast(1L)
        return estimateTokens(messages) > threshold
    }

    /** OpenCode V2 head/tail truncation for each individual tool result. */
    fun truncateToolObservationsWithOpenCode(
        text: String,
        limits: OpenCodeLimits,
    ): String {
        if (text.isEmpty()) return text
        val matches = TOOL_RESULT_REGEX.findAll(text).toList()
        if (matches.isEmpty()) {
            return truncateOpenCodeText(text, limits)
        }

        val result = StringBuilder()
        var lastEnd = 0
        for (match in matches) {
            result.append(truncateOpenCodeText(text.substring(lastEnd, match.range.first), limits))
            result.append(match.groupValues[1])
            result.append(truncateOpenCodeText(match.groupValues[2], limits))
            result.append(match.groupValues[3])
            lastEnd = match.range.last + 1
        }
        result.append(truncateOpenCodeText(text.substring(lastEnd), limits))
        return result.toString()
    }

    private fun truncateOpenCodeText(text: String, limits: OpenCodeLimits): String {
        // ViewModel may already have retained the full output and added the
        // retention note. truncateToolOutput returns such bounded text unchanged;
        // do not skip limiting based on marker-like user content.
        return OpenCodeLimits.truncateToolOutput(
            text,
            limits.toolOutputMaxLines,
            limits.toolOutputMaxBytes,
        )
    }

    /** Обрезает текст с явной подсказкой, как его дочитать. */
    fun truncateText(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.length <= maxChars) return text
        return text.take(maxChars) + TRUNCATION_NOTE
    }

    /**
     * Обрезает каждый <tool_result> отдельно, сохраняя теги и остальные наблюдения.
     * Это важнее обрезки всей партии: иначе могли бы потеряться следующие инструменты.
     */
    fun truncateToolObservations(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.length <= maxChars) return text
        val matches = TOOL_RESULT_REGEX.findAll(text).toList()
        if (matches.isEmpty()) return truncateText(text, maxChars)

        val result = StringBuilder()
        var lastEnd = 0
        for (match in matches) {
            result.append(truncateText(text.substring(lastEnd, match.range.first), maxChars))
            result.append(match.groupValues[1])
            result.append(truncateText(match.groupValues[2], maxChars))
            result.append(match.groupValues[3])
            lastEnd = match.range.last + 1
        }
        result.append(truncateText(text.substring(lastEnd), maxChars))
        return result.toString()
    }
}

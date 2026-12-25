package com.klischa.llmnotes.agent

import com.klischa.llmnotes.api.ApiChatMessage

/**
 * Бюджет контекста и безопасное сокращение наблюдений (Этап 4).
 *
 * Точный токенизатор провайдера здесь не требуется: для планирования используется
 * консервативная эвристика chars/4. Изображения учитываются по размеру data URL,
 * а каждый message добавляет небольшой служебный overhead.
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

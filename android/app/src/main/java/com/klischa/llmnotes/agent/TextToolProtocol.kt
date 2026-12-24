package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentToolCall
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromString
import org.json.JSONArray
import org.json.JSONObject

/**
 * Строгий текстовый протокол вызовов инструментов для провайдеров без нативного
 * tool calling (веб-чат DeepSeek, Этап 2). В отличие от терпимого парсера
 * [com.klischa.llmnotes.AgentTools.extractToolCallsDetailed], здесь блок
 * `<tool_call>` обязан быть валидным JSON вида `{"tool": "...", "args": {...}}`
 * (десериализация через kotlinx.serialization), иначе попытка помечается
 * [TextToolParseResult.Malformed] — и вызывающий код делает один ретрай с
 * обратной связью. Фолбэк для моделей, которые умеют только текст, сохранён:
 * [TextToolParseResult.NoCalls] — обычный ответ без вызовов.
 */
object TextToolProtocol {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
    }

    private val blockRegex = Regex(
        """<tool_call>\s*(.*?)\s*</tool_call>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )

    @Serializable
    private data class TextToolCallDto(
        val tool: String,
        val args: JsonObject = JsonObject(emptyMap())
    )

    sealed interface TextToolParseResult {
        data class Success(val calls: List<AgentToolCall>) : TextToolParseResult
        data object NoCalls : TextToolParseResult
        data class Malformed(val reason: String) : TextToolParseResult
    }

    /**
     * Парсит все `<tool_call>`-блоки ответа. [allowedTools] — множество имён,
     * которые принимаются; вызов вне множества считается ошибкой парсинга
     * (модель должна повторить с валидным именем).
     */
    fun parse(answer: String, allowedTools: Set<String>): TextToolParseResult {
        val blocks = blockRegex.findAll(answer).map { it.groupValues[1] }.toList()
        if (blocks.isEmpty()) return TextToolParseResult.NoCalls

        val calls = mutableListOf<AgentToolCall>()
        for (block in blocks) {
            val dto = try {
                json.decodeFromString<TextToolCallDto>(block.trim())
            } catch (e: Exception) {
                return TextToolParseResult.Malformed(
                    "невалидный JSON в <tool_call>: ${e.message?.take(160)}"
                )
            }
            if (dto.tool.isBlank()) {
                return TextToolParseResult.Malformed("пустое имя инструмента в <tool_call>")
            }
            if (dto.tool !in allowedTools) {
                return TextToolParseResult.Malformed(
                    "неизвестный инструмент '${dto.tool}'; разрешены: ${allowedTools.sorted().joinToString()}"
                )
            }
            calls += AgentToolCall(
                tool = dto.tool,
                args = toOrgJsonObject(dto.args),
                rawJson = block.trim()
            )
        }
        return TextToolParseResult.Success(calls)
    }

    /** Сообщение-исправление для единственного ретрая после [TextToolParseResult.Malformed]. */
    fun retryPrompt(reason: String): String =
        "Ошибка разбора <tool_call>: $reason. Повтори вызов инструмента в строго валидном JSON " +
            "внутри <tool_call>{\"tool\": \"имя_инструмента\", \"args\": {...}}</tool_call> " +
            "(только имя из списка инструментов, args — объект JSON). Не пиши лишних тегов."

    private fun toOrgJsonObject(element: JsonElement): JSONObject {
        if (element !is JsonObject) return JSONObject()
        val obj = JSONObject()
        for ((key, value) in element) {
            obj.put(key, toJavaValue(value))
        }
        return obj
    }

    private fun toJavaValue(element: JsonElement): Any = when (element) {
        is JsonObject -> toOrgJsonObject(element)
        is kotlinx.serialization.json.JsonArray -> JSONArray(
            element.map { toJavaValue(it) }.toTypedArray()
        )
        is kotlinx.serialization.json.JsonPrimitive -> when {
            element.isString -> element.content
            element.content == "true" -> true
            element.content == "false" -> false
            element.content.toDoubleOrNull() != null ->
                element.content.toLongOrNull() ?: element.content.toDouble()
            else -> element.content
        }
        else -> element.toString()
    }
}

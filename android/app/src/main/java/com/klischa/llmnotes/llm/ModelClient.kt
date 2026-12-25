package com.klischa.llmnotes.llm

import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.agent.ToolDefinition
import com.klischa.llmnotes.api.ApiChatMessage

/**
 * Единый транспорт генерации (Этап 1).
 *
 * Движок ([com.klischa.llmnotes.agent.AgentEngine]) знает только этот интерфейс:
 * различия между облачными провайдерами и локальной GGUF-моделью выражаются
 * в реализации и в [capabilities], а не в `if (provider == LOCAL_GGUF)`
 * внутри логики шагов. Параметр `tools` появится на Этапе 2.
 */
interface ModelClient {
    /** Идентификатор клиента для логов и диагностики, напр. "openai-compatible:openrouter". */
    val id: String

    val capabilities: ModelCapabilities

    /**
     * Потоково генерирует один шаг по [messages]. Каждый кусок текста передаётся
     * в [onToken] по мере прихода; [isCancelled] опрашивается клиентом при
     * получении кусков и перед отправкой запроса. [tools] — нативные инструменты
     * для поддерживающих их клиентов; локальная модель и текстовый протокол
     * получают пустой список.
     */
    suspend fun stream(
        messages: List<ApiChatMessage>,
        tools: List<ToolDefinition> = emptyList(),
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        /** Optional per-request output cap; null preserves the provider default. */
        maxTokens: Int? = null
    ): ModelStreamResult
}

/**
 * Результат одного шага. [finishReason] и [nativeToolCalls] есть только у
 * OpenAI-совместимых клиентов; локальная модель возвращает их пустыми.
 * [generatedTokenCount] заполняется, когда транспорт или нативный движок сообщает
 * точное число output tokens; иначе движок помечает оценку как приблизительную.
 */
data class ModelStreamResult(
    val finishReason: String? = null,
    val nativeToolCalls: List<AgentToolCall> = emptyList(),
    /** Exact output-token count reported by the provider or native engine. */
    val generatedTokenCount: Int? = null
) {
    val generatedTokensAreApproximate: Boolean
        get() = generatedTokenCount == null
}

/**
 * Поведение клиента, от которого движок зависит вместо проверки провайдера:
 * лимит истории, компактность скиллов, нативные `tool_calls`, продолжение
 * по `length`, итоговый шаг на лимите шагов и тексты восстановления.
 * Значения по умолчанию — облачный OpenAI-совместимый клиент.
 */
data class ModelCapabilities(
    val isLocal: Boolean = false,
    val supportsNativeToolCalls: Boolean = true,
    val supportsLengthContinuation: Boolean = true,
    val summarizeOnStepLimit: Boolean = true,
    val supportsVision: Boolean = true,
    val historyLimit: Int = 10,
    /** Консервативный бюджет контекста для эвристики chars/4 (Этап 4). */
    val contextWindowTokens: Int = 32_768,
    /** Optional provider limits used by the OpenCode V2 policy. */
    /** Actual catalog context limit (`limit.context`), not the legacy fallback. */
    val contextLimitTokens: Int? = null,
    val contextInputWindowTokens: Int? = null,
    val contextOutputTokens: Int? = null,
    /** True when the catalog reported either a real context or input window. */
    val contextWindowMetadataKnown: Boolean = false,
    /** Legacy reserve for non-V2 contours; V2 computes its own reserve/output limit. */
    val reservedOutputTokens: Int = 8_192,
    val compactSkills: Boolean = false,
    val observationMaxChars: Int? = null,
    val malformedAnswerPreviewChars: Int = 400,
    val notifyObservationStep: Boolean = true,
    val recovery: RecoveryPrompts = RecoveryPrompts.cloud(),
    /** Общий лимит генерации одного агентного запуска; 0 или отрицательное — без лимита. */
    val maxRunTokens: Int = 8_192
) {
    /** Effective input window: input is capped by context when both are known. */
    val compactionWindowTokens: Int?
        get() = if (!contextWindowMetadataKnown) {
            null
        } else {
            val context = contextLimitTokens ?: contextWindowTokens
            contextInputWindowTokens?.let { minOf(it, context) } ?: context
        }
}

/**
 * Тексты восстановления после ложной остановки шага (битый `<tool_call>`,
 * пустой ответ, обрыв по лимиту длины) и суффикс наблюдения.
 * Облачный и локальный клиенты исторически использовали разные формулировки —
 * они сохранены как два набора; движок не знает, откуда они взялись.
 */
data class RecoveryPrompts(
    val malformed: (String?) -> String,
    val blank: (String?) -> String,
    val malformedStatus: (Int) -> String,
    val blankStatus: String,
    val observationSuffix: String,
    val lengthContinuationPrompt: String,
    val stepLimitPrompt: (Int) -> String
) {
    companion object {
        fun cloud(): RecoveryPrompts = RecoveryPrompts(
            malformed = { reason ->
                "Ошибка разбора <tool_call>: ${reason ?: "некорректный JSON"}. " +
                    "Повтори вызов инструмента в строго валидном JSON внутри <tool_call>{\\\"tool\\\": \\\"имя\\\", \\\"args\\\": {...}}</tool_call> " +
                    "(экранируй переносы строк как \\\\n и кавычки как \\\\\\\"). Не пиши лишних тегов."
            },
            blank = { finishReason ->
                if (finishReason == "length") {
                    "Твои рассуждения оборвались по лимиту длины ответа. Сразу вызови нужный инструмент через <tool_call> или кратко ответь пользователю на русском языке."
                } else {
                    "Ты завершил рассуждение, но не вызвал инструмент и не написал ответ пользователю. " +
                        "Если нужно выполнить действие — выведи валидный блок <tool_call>{\"tool\": \"...\", \"args\": {...}}</tool_call>, " +
                        "иначе дай понятный итоговый ответ пользователю на русском языке."
                }
            },
            malformedStatus = { attempt -> "Агент исправляет формат команды (попытка $attempt)..." },
            blankStatus = "Агент продолжает работу после рассуждения...",
            observationSuffix =
                "Проанализируй результат и продолжи выполнение задачи (вызови следующий инструмент через <tool_call>, если нужно) или дай итоговый ответ пользователю на русском языке.",
            lengthContinuationPrompt =
                "Твой ответ оборвался из-за лимита длины. Продолжи строго с того места, где остановился, не повторяя уже написанное.",
            stepLimitPrompt = { maxSteps ->
                "Достигнут лимит шагов агента ($maxSteps). Не вызывай больше инструменты — кратко подведи итог выполненных действий и укажи, что осталось сделать, на русском языке."
            }
        )

        fun local(): RecoveryPrompts = RecoveryPrompts(
            malformed = { reason ->
                "Ошибка формата <tool_call> (${reason ?: "некорректный JSON"}). " +
                    "Повтори вызов инструмента в валидном JSON: <tool_call>{\"tool\": \"...\", \"args\": {...}}</tool_call>."
            },
            blank = {
                "Дай итоговый ответ пользователю на русском языке или вызови инструмент через <tool_call>."
            },
            malformedStatus = { "Агент исправляет формат команды..." },
            blankStatus = "Агент продолжает после рассуждения...",
            observationSuffix = "Продолжи задачу или ответь пользователю на русском языке.",
            lengthContinuationPrompt =
                "Твой ответ оборвался из-за лимита длины. Продолжи строго с того места, где остановился, не повторяя уже написанное.",
            stepLimitPrompt = { maxSteps ->
                "Достигнут лимит шагов агента ($maxSteps). Не вызывай больше инструменты — кратко подведи итог выполненных действий и укажи, что осталось сделать, на русском языке."
            }
        )
    }
}

/** Фичефлаги транспортных клиентов. Локальный GGUF отключён: UI его не предлагает. */
object LLMFlags {
    const val LOCAL_GGUF_ENABLED: Boolean = false
}

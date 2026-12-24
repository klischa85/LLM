package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.AgentTools
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.api.ApiChatMessage

/**
 * Результат одного вызова источника шагов (облачный HTTP API или локальный GGUF).
 *
 * [finishReason] и [nativeToolCalls] есть только у облачного контура; локальный
 * источник возвращает их пустыми, и движок ведёт себя так же, как раньше ветка 2.
 */
data class AgentStepOutcome(
    val finishReason: String? = null,
    val nativeToolCalls: List<AgentToolCall> = emptyList()
)

/**
 * Источник одного шага генерации. Единственное место, где движок различает
 * облако и локальную модель: всё остальное (парсинг вызовов, подтверждения,
 * восстановление после битых вызовов, стоп-условия) — один общий цикл.
 */
interface AgentStepSource {
    /**
     * Генерирует один шаг по [history]. Каждый полученный кусок текста передаётся
     * в [onToken] по мере прихода (движок отвечает за счётчики и живой предпросмотр).
     */
    suspend fun generateStep(
        history: List<ApiChatMessage>,
        onToken: (String) -> Unit
    ): AgentStepOutcome
}

/** Результат выполнения одной партии вызовов инструментов. */
data class AgentToolBatchResult(
    val observation: String,
    val imageDataUrls: List<String> = emptyList()
)

/**
 * Исполнитель инструментов. Реализация живёт в ViewModel, потому что подтверждения
 * и живой статус принадлежат UI-состоянию; движок знает только этот контракт.
 */
interface AgentToolExecutor {
    suspend fun executeBatch(
        calls: List<AgentToolCall>,
        reasoningText: String,
        isCancelled: () -> Boolean
    ): AgentToolBatchResult
}

/**
 * События цикла для UI. ViewModel реализует их через `_uiState.update`, движок
 * сам собирает отображаемый текст (префикс шагов + продолжение + текущий шаг).
 */
interface AgentEventSink {
    /** Живой предпросмотр текущего ответа: текст, токены и скорость генерации. */
    fun onLiveText(displayText: String, totalTokens: Int, elapsedSeconds: Float, tokensPerSecond: Float)

    /** Статусная строка цикла («Агент анализирует результат…», «Агент формирует итог…»). */
    fun onStatus(message: String)
}

/**
 * Поведение цикла, в котором облачный и локальный контуры раньше различались.
 * Значения по умолчанию — поведение облачного контура; локальный источник
 * получает свою конфигурацию в ViewModel. Этап 6 заменит часть флагов
 * настоящими стоп-условиями, Этап 2 — текстовый протокол на нативный.
 */
data class AgentEngineConfig(
    val maxSteps: Int,
    val maxConsecutiveRecoveries: Int = 2,
    val agentEnabled: Boolean = true,
    val planOnlyMode: Boolean = false,
    /** Облако: нативные `tool_calls` допустимы как запасной источник вызовов. */
    val supportsNativeToolCalls: Boolean = false,
    /** Облако: продолжение ответа, оборванного по лимиту длины (`finishReason == "length"`). */
    val supportsLengthContinuation: Boolean = false,
    /** Облако: на достижении лимита шагов — отдельный итоговый шаг вместо обрыва. */
    val summarizeOnStepLimit: Boolean = false,
    /** Локальный контур обрезал наблюдение до 4000 символов; облако — нет. */
    val observationMaxChars: Int? = null,
    /** Облако: скриншоты браузерных инструментов отдаются модели, если провайдер видит изображения. */
    val supportsVision: Boolean = false,
    /** Сколько символов ответа прикладывать к промпту восстановления от битого `<tool_call>`. */
    val malformedAnswerPreviewChars: Int = 400,
    /** Статус после выполнения инструментов. Локальный контур раньше его не ставил. */
    val notifyObservationStep: Boolean = true,
    val malformedStatus: (Int) -> String = { attempt -> "Агент исправляет формат команды (попытка $attempt)..." },
    val blankStatus: String = "Агент продолжает работу после рассуждения...",
    val malformedPrompt: (String?) -> String = { reason ->
        "Ошибка разбора <tool_call>: ${reason ?: "некорректный JSON"}. " +
            "Повтори вызов инструмента в строго валидном JSON внутри <tool_call>{\\\"tool\\\": \\\"имя\\\", \\\"args\\\": {...}}</tool_call> " +
            "(экранируй переносы строк как \\\\n и кавычки как \\\\\\\"). Не пиши лишних тегов."
    },
    val blankPrompt: (String?) -> String = { finishReason ->
        if (finishReason == "length") {
            "Твои рассуждения оборвались по лимиту длины ответа. Сразу вызови нужный инструмент через <tool_call> или кратко ответь пользователю на русском языке."
        } else {
            "Ты завершил рассуждение, но не вызвал инструмент и не написал ответ пользователю. " +
                "Если нужно выполнить действие — выведи валидный блок <tool_call>{\"tool\": \"...\", \"args\": {...}}</tool_call>, " +
                "иначе дай понятный итоговый ответ пользователю на русском языке."
        }
    },
    val lengthContinuationPrompt: String =
        "Твой ответ оборвался из-за лимита длины. Продолжи строго с того места, где остановился, не повторяя уже написанное.",
    val observationSuffix: String =
        "Проанализируй результат и продолжи выполнение задачи (вызови следующий инструмент через <tool_call>, если нужно) или дай итоговый ответ пользователю на русском языке.",
    val stepLimitPrompt: (Int) -> String = { maxSteps ->
        "Достигнут лимит шагов агента ($maxSteps). Не вызывай больше инструменты — кратко подведи итог выполненных действий и укажи, что осталось сделать, на русском языке."
    }
)

/** Итог запуска движка. Сохранение в БД и виджет — ответственность вызывающего. */
data class AgentRunResult(
    val finalText: String,
    val totalTokens: Int,
    val steps: List<com.klischa.llmnotes.AgentStepLog>,
    val cancelled: Boolean
)

/**
 * Единый цикл Plan -> Act -> Observe (Этап 0).
 *
 * До рефакторинга этот цикл был продублирован в `LLMViewModel.sendMessage`:
 * ветка 1 для облачных провайдеров и ветка 2 для локального GGUF. Теперь цикл
 * один; различия контуров сведены к [AgentStepSource] и [AgentEngineConfig].
 * Поведение шагов сохранено: порядок проверок восстановления, лимиты,
 * формулировки промптов восстановления и итоговый шаг на лимите шагов.
 */
object AgentEngine {

    suspend fun run(
        session: AgentSession,
        initialHistory: List<ApiChatMessage>,
        stepSource: AgentStepSource,
        toolExecutor: AgentToolExecutor,
        config: AgentEngineConfig,
        isCancelled: () -> Boolean,
        sink: AgentEventSink
    ): AgentRunResult {
        session.initHistory(initialHistory)
        val startTime = System.currentTimeMillis()
        var totalTokens = 0
        var finalStepText = ""
        var accumulatedAnswerParts = StringBuilder()
        var consecutiveRecoveries = 0
        var lengthContinuationUsed = false

        fun publishLive(stepBuilder: StringBuilder, priorContinuationPrefix: String) {
            val elapsedSec = (System.currentTimeMillis() - startTime) / 1000f
            val speed = if (elapsedSec > 0.05f) totalTokens / elapsedSec else 0.0f
            sink.onLiveText(
                displayText = session.stepsPrefix() + priorContinuationPrefix +
                    ThoughtParser.cleanStopTokens(stepBuilder.toString()),
                totalTokens = totalTokens,
                elapsedSeconds = elapsedSec,
                tokensPerSecond = speed
            )
        }

        for (step in 1..config.maxSteps) {
            if (isCancelled()) break
            val stepBuilder = StringBuilder()
            val priorContinuationPrefix = if (accumulatedAnswerParts.isNotEmpty()) {
                accumulatedAnswerParts.toString() + "\n"
            } else ""

            val outcome = stepSource.generateStep(session.history()) { tokenPiece ->
                if (!isCancelled()) {
                    totalTokens++
                    session.addTokens(1)
                    stepBuilder.append(tokenPiece)
                    publishLive(stepBuilder, priorContinuationPrefix)
                }
            }

            if (isCancelled()) break

            val stepRaw = ThoughtParser.cleanStopTokens(stepBuilder.toString())
            finalStepText = if (priorContinuationPrefix.isNotEmpty()) {
                priorContinuationPrefix + stepRaw
            } else {
                stepRaw
            }

            val extraction = if (config.agentEnabled && !config.planOnlyMode && !isCancelled()) {
                AgentTools.extractToolCallsDetailed(stepRaw)
            } else {
                com.klischa.llmnotes.ToolCallExtraction(emptyList())
            }
            val toolCalls = when {
                extraction.calls.isNotEmpty() -> extraction.calls
                config.supportsNativeToolCalls && !isCancelled() &&
                    outcome.nativeToolCalls.isNotEmpty() -> outcome.nativeToolCalls
                else -> emptyList()
            }

            if (toolCalls.isNotEmpty()) {
                val stepReasoning = ThoughtParser.parse(stepRaw, isStreaming = false).thinkingText.orEmpty()
                consecutiveRecoveries = 0
                accumulatedAnswerParts = StringBuilder()

                if (step < config.maxSteps) {
                    val batch = toolExecutor.executeBatch(
                        calls = toolCalls,
                        reasoningText = stepReasoning,
                        isCancelled = isCancelled
                    )
                    if (isCancelled()) break

                    // Передаём в историю чистый assistant-ход без <think>...</think>,
                    // иначе DeepSeek-R1 / Qwen3 обрывают рассуждение с </think> или </tool_call>!
                    session.addHistory(
                        ApiChatMessage(
                            "assistant",
                            AgentTools.buildAssistantTurnForHistory(stepRaw, toolCalls)
                        )
                    )
                    val observation = config.observationMaxChars?.let { batch.observation.take(it) }
                        ?: batch.observation
                    session.addHistory(
                        ApiChatMessage(
                            role = "user",
                            content = "$observation\n\n${config.observationSuffix}",
                            imageDataUrls = if (config.supportsVision) batch.imageDataUrls else emptyList()
                        )
                    )
                    if (config.notifyObservationStep) {
                        sink.onStatus("Агент анализирует результат (шаг ${step + 1})...")
                    }
                    continue
                }

                if (!config.summarizeOnStepLimit) break

                // Достигнут лимит шагов — просим модель подвести итог вместо резкого обрыва.
                session.addHistory(
                    ApiChatMessage(
                        "assistant",
                        AgentTools.buildAssistantTurnForHistory(stepRaw, toolCalls)
                    )
                )
                session.addHistory(ApiChatMessage("user", config.stepLimitPrompt(config.maxSteps)))
                sink.onStatus("Агент формирует итог...")
                val summaryBuilder = StringBuilder()
                stepSource.generateStep(session.history()) { piece ->
                    if (!isCancelled()) {
                        totalTokens++
                        session.addTokens(1)
                        summaryBuilder.append(piece)
                        publishLive(summaryBuilder, "")
                    }
                }
                finalStepText = ThoughtParser.cleanStopTokens(summaryBuilder.toString())
                break
            }

            // Инструменты не извлечены — проверяем, не произошла ли ложная остановка
            // (битый <tool_call>, пустой ответ после </think> или обрыв по length).
            if (config.agentEnabled && !isCancelled() && step < config.maxSteps) {
                val parsedStep = ThoughtParser.parse(stepRaw, isStreaming = false)

                if (extraction.hadMalformedAttempt &&
                    consecutiveRecoveries < config.maxConsecutiveRecoveries
                ) {
                    consecutiveRecoveries++
                    val cleanNote = parsedStep.answerText
                        .take(config.malformedAnswerPreviewChars)
                        .ifBlank { "(некорректный вызов инструмента)" }
                    session.addHistory(ApiChatMessage("assistant", cleanNote))
                    session.addHistory(
                        ApiChatMessage("user", config.malformedPrompt(extraction.malformedReason))
                    )
                    sink.onStatus(config.malformedStatus(consecutiveRecoveries))
                    continue
                }

                if (parsedStep.answerText.isBlank() &&
                    consecutiveRecoveries < config.maxConsecutiveRecoveries
                ) {
                    consecutiveRecoveries++
                    // Строгое чередование user -> assistant -> user (важно для DeepSeek R1 / Anthropic / Qwen).
                    session.addHistory(ApiChatMessage("assistant", "(рассуждение завершено)"))
                    session.addHistory(ApiChatMessage("user", config.blankPrompt(outcome.finishReason)))
                    sink.onStatus(config.blankStatus)
                    continue
                }

                if (config.supportsLengthContinuation && outcome.finishReason == "length" &&
                    parsedStep.answerText.isNotBlank() && !lengthContinuationUsed
                ) {
                    lengthContinuationUsed = true
                    accumulatedAnswerParts.append(parsedStep.answerText)
                    session.addHistory(ApiChatMessage("assistant", parsedStep.answerText))
                    session.addHistory(ApiChatMessage("user", config.lengthContinuationPrompt))
                    sink.onStatus("Агент продолжает обрезанный ответ...")
                    continue
                }
            }

            break
        }

        return AgentRunResult(
            finalText = session.stepsPrefix() + AgentTools.stripToolCallBlocks(finalStepText),
            totalTokens = totalTokens,
            steps = session.steps(),
            cancelled = isCancelled()
        )
    }
}

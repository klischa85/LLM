package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.AgentTools
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.llm.ModelClient
import com.klischa.llmnotes.llm.RecoveryPrompts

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
 * настоящими стоп-условиями.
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
    /** Локальный контур обрезает наблюдение до 4000; облако использует лимит Этапа 4. */
    val observationMaxChars: Int? = null,
    /** Облако: скриншоты браузерных инструментов отдаются модели, если провайдер видит изображения. */
    val supportsVision: Boolean = false,
    /** Сколько символов ответа прикладывать к промпту восстановления от битого `<tool_call>`. */
    val malformedAnswerPreviewChars: Int = 400,
    /** Статус после выполнения инструментов. Локальный контур раньше его не ставил. */
    val notifyObservationStep: Boolean = true,
    val malformedStatus: (Int) -> String = RecoveryPrompts.cloud().malformedStatus,
    val blankStatus: String = RecoveryPrompts.cloud().blankStatus,
    val malformedPrompt: (String?) -> String = RecoveryPrompts.cloud().malformed,
    val blankPrompt: (String?) -> String = RecoveryPrompts.cloud().blank,
    val lengthContinuationPrompt: String = RecoveryPrompts.cloud().lengthContinuationPrompt,
    val observationSuffix: String = RecoveryPrompts.cloud().observationSuffix,
    val stepLimitPrompt: (Int) -> String = RecoveryPrompts.cloud().stepLimitPrompt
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
 * один; различия контуров сведены к [ModelClient] (транспорт и
 * `capabilities`) и [AgentEngineConfig] (поведение цикла). Движок не знает,
 * облачный это провайдер или локальная модель. Поведение шагов сохранено:
 * порядок проверок восстановления, лимиты, формулировки промптов
 * восстановления и итоговый шаг на лимите шагов.
 */
object AgentEngine {

    suspend fun run(
        session: AgentSession,
        initialHistory: List<ApiChatMessage>,
        modelClient: ModelClient,
        toolExecutor: AgentToolExecutor,
        config: AgentEngineConfig,
        isCancelled: () -> Boolean,
        sink: AgentEventSink
    ): AgentRunResult {
        session.initHistory(initialHistory)
        // Нативные tools — только клиентам, которые их поддерживают; остальные
        // (локальная модель, Anthropic) работают по текстовому протоколу.
        val tools: List<ToolDefinition> = if (config.agentEnabled && !config.planOnlyMode &&
            config.supportsNativeToolCalls
        ) {
            ToolRegistry.all
        } else {
            emptyList()
        }
        val startTime = System.currentTimeMillis()
        var totalTokens = 0
        var finalStepText = ""
        var accumulatedAnswerParts = StringBuilder()
        var consecutiveRecoveries = 0
        var lengthContinuationUsed = false

        /** Возвращает true, если компакция прервана отменой. */
        suspend fun compactHistoryIfNeeded(): Boolean {
            if (isCancelled() || !config.agentEnabled) return isCancelled()
            val historyForBudget = session.history()
            val capabilities = modelClient.capabilities
            if (!ContextBuilder.shouldCompact(
                    historyForBudget,
                    capabilities.contextWindowTokens,
                    capabilities.reservedOutputTokens
                )
            ) {
                return false
            }

            // Summary идёт напрямую через ModelClient, поэтому компакция не рекурсивна.
            sink.onStatus("Агент компактирует контекст...")
            val compaction = Compactor.compact(
                messages = historyForBudget,
                modelClient = modelClient,
                isCancelled = isCancelled
            )
            totalTokens += compaction.tokensUsed
            session.addTokens(compaction.tokensUsed)
            if (compaction.cancelled) return true
            if (compaction.compacted) session.replaceHistory(compaction.history)
            return isCancelled()
        }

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
            if (compactHistoryIfNeeded()) break

            val stepBuilder = StringBuilder()
            val priorContinuationPrefix = if (accumulatedAnswerParts.isNotEmpty()) {
                accumulatedAnswerParts.toString() + "\n"
            } else ""

            // onToken передаётся явно: trailing lambda привязалась бы к isCancelled.
            val outcome = modelClient.stream(
                messages = session.history(),
                tools = tools,
                onToken = { tokenPiece ->
                    if (!isCancelled()) {
                        totalTokens++
                        session.addTokens(1)
                        stepBuilder.append(tokenPiece)
                        publishLive(stepBuilder, priorContinuationPrefix)
                    }
                },
                isCancelled = isCancelled
            )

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
            // Нативные tool_calls авторитетны (их прислал провайдер); текстовый
            // <tool_call> — резервный путь для моделей, которые их не вернули.
            val toolCalls = when {
                config.supportsNativeToolCalls && !isCancelled() &&
                    outcome.nativeToolCalls.isNotEmpty() -> outcome.nativeToolCalls
                extraction.calls.isNotEmpty() -> extraction.calls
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
                    // Локальный контур сохраняет свой более строгий лимит 4000;
                    // облачный получает общий лимит 8000 символов на результат.
                    val observationLimit = config.observationMaxChars
                        ?: ContextBuilder.DEFAULT_TOOL_RESULT_MAX_CHARS
                    val observation = ContextBuilder.truncateToolObservations(
                        batch.observation,
                        observationLimit
                    )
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
                if (compactHistoryIfNeeded()) break
                sink.onStatus("Агент формирует итог...")
                val summaryBuilder = StringBuilder()
                modelClient.stream(
                    messages = session.history(),
                    tools = emptyList(),
                    onToken = { piece ->
                        if (!isCancelled()) {
                            totalTokens++
                            session.addTokens(1)
                            summaryBuilder.append(piece)
                            publishLive(summaryBuilder, "")
                        }
                    },
                    isCancelled = isCancelled
                )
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

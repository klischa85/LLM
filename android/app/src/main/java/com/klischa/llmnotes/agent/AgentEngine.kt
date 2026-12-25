package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.AgentToolResult
import com.klischa.llmnotes.AgentTools
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.llm.ModelCapabilities
import com.klischa.llmnotes.llm.ModelClient
import com.klischa.llmnotes.llm.ModelStreamResult
import com.klischa.llmnotes.llm.RecoveryPrompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Результат выполнения одной партии вызовов инструментов. */
data class AgentToolBatchResult(
    val observation: String,
    val imageDataUrls: List<String> = emptyList()
)

/**
 * Исполнитель инструментов. Реализация живёт в ViewModel, потому что подтверждения
 * и живой статус принадлежат UI-состоянию; движок знает только этот контракт.
 * Исполнитель ограничивает каждый фактический вызов инструмента таймаутом;
 * ожидание подтверждения пользователя в этот таймаут не входит.
 */
interface AgentToolExecutor {
    /** True для batch timeout, включающего ожидание approval; ViewModel переопределяет false. */
    val timeoutIncludesApproval: Boolean get() = true

    suspend fun executeBatch(
        calls: List<AgentToolCall>,
        reasoningText: String,
        isCancelled: () -> Boolean,
        modelStep: Int = 0,
        tokens: Int? = null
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

/** Причина принудительной остановки агентного запуска, не связанная с отменой пользователем. */
enum class AgentStopReason {
    STEP_LIMIT,
    TOKEN_LIMIT,
    REPEATED_CALL
}

/**
 * Поведение цикла, в котором облачный и локальный контуры раньше различались.
 * Значения по умолчанию сохраняют прежнее поведение; лимиты Этапа 6 можно
 * переопределить без изменения транспортного клиента.
 */
data class AgentEngineConfig(
    val maxSteps: Int,
    val maxConsecutiveRecoveries: Int = 2,
    val agentEnabled: Boolean = true,
    /** PLAN produces a plan only; BUILD applies the normal tool policy. */
    val executionMode: AgentExecutionMode = AgentExecutionMode.BUILD,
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
    val stepLimitPrompt: (Int) -> String = RecoveryPrompts.cloud().stepLimitPrompt,
    /** Общий лимит токенов генерации одного запуска; 0 или отрицательное значение отключает лимит. */
    val maxTokens: Int = Int.MAX_VALUE,
    /** Остановить batch до выполнения вызова, если он повторяется подряд столько раз. */
    val maxConsecutiveIdenticalCalls: Int = 3,
    /** Таймаут фактического выполнения инструмента; ожидание одобрения не включено. */
    val toolTimeoutMs: Long = 30_000L,
    /** Optional allowlist used by restricted subagent sessions. Null means all tools. */
    val allowedToolNames: Set<String>? = null,
    /**
     * OpenCode V2 policy for the cloud primary agent. Null preserves the legacy
     * local/subagent behavior, including their fixed step and token budgets.
     */
    val openCodeLimits: OpenCodeLimits? = null
) {
    /** Central execution guard; native calls and text fallback both honor it. */
    val toolExecutionEnabled: Boolean
        get() = agentEnabled && executionMode == AgentExecutionMode.BUILD

    /** Applies the optional session allowlist to both native and textual calls. */
    fun allowsTool(name: String): Boolean =
        allowedToolNames == null || name in allowedToolNames
}

/** Итог запуска движка. Сохранение в БД и виджет — ответственность вызывающего. */
data class AgentRunResult(
    val finalText: String,
    val totalTokens: Int,
    val steps: List<com.klischa.llmnotes.AgentStepLog>,
    val cancelled: Boolean,
    val stopReason: AgentStopReason? = null,
    /** True when this run produced a compacted history that the caller should persist. */
    val compactionApplied: Boolean = false,
    /** False only when every model call supplied an exact output-token count. */
    val tokensAreApproximate: Boolean = true,
    /** Time spent in model requests, excluding tool execution and approval waits. */
    val generationTimeSeconds: Float = 0.0f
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
        val tools: List<ToolDefinition> = if (config.toolExecutionEnabled &&
            config.supportsNativeToolCalls
        ) {
            val allowedToolNames = config.allowedToolNames
            ToolRegistry.all.filter { allowedToolNames == null || it.name in allowedToolNames }
        } else {
            emptyList()
        }
        var totalTokens = 0
        var hasApproximateTokenCount = false
        var generationTimeMillis = 0L
        var activeModelStartedAt: Long? = null
        var finalStepText = ""
        var accumulatedAnswerParts = StringBuilder()
        var consecutiveRecoveries = 0
        var lengthContinuationUsed = false
        var stopReason: AgentStopReason? = null
        var tokenLimitReached = false
        var lastCallSignature: String? = null
        var consecutiveIdenticalCalls = 0
        var compactionApplied = false
        var skipAutoCompactionOnce = false

        fun tokenBudgetExhausted(): Boolean =
            config.maxTokens > 0 && totalTokens >= config.maxTokens

        fun markTokenLimit() {
            tokenLimitReached = true
            stopReason = AgentStopReason.TOKEN_LIMIT
        }

        /** Cancellation модели включает и budget: он не помечается как отмена пользователем. */
        fun generationCancelled(): Boolean =
            isCancelled() || tokenLimitReached || tokenBudgetExhausted()

        /** Adjusts both run and session totals, including downward reconciliation. */
        fun adjustTotalTokens(delta: Int) {
            if (delta == 0) return
            totalTokens = (totalTokens.toLong() + delta)
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
            session.adjustTokens(delta)
        }

        /**
         * Учитывает принятый текстовый кусок по длине всего сгенерированного текста.
         * Один callback может содержать несколько токенов, поэтому счётчик
         * не увеличивается на 1 за каждый callback.
         */
        fun accountToken(tokenPiece: String, counter: GeneratedTokenCounter): Boolean {
            if (isCancelled() || tokenLimitReached) return false
            if (tokenBudgetExhausted()) {
                markTokenLimit()
                return false
            }
            val addedTokens = counter.add(tokenPiece)
            adjustTotalTokens(addedTokens)
            if (tokenBudgetExhausted()) markTokenLimit()
            return true
        }

        /** Reconciles one model call without adding its usage a second time. */
        fun reconcileCall(
            result: ModelStreamResult,
            counter: GeneratedTokenCounter,
            tokensBeforeCall: Int
        ) {
            val exactCount = result.generatedTokenCount
            if (exactCount == null) hasApproximateTokenCount = true
            session.setTokensAreApproximate(hasApproximateTokenCount)
            val callTokens = exactCount?.coerceAtLeast(0) ?: counter.value
            val targetTotal = (tokensBeforeCall.toLong() + callTokens)
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
            val delta = targetTotal - totalTokens
            totalTokens = targetTotal
            session.adjustTokens(delta)
            counter.reconcile(callTokens, exactCount != null)
        }

        /**
         * Wraps every model request, including compaction, so exact usage and
         * generation-only timing have one implementation and no double counting.
         */
        val accountingClient = object : ModelClient {
            override val id: String
                get() = modelClient.id

            override val capabilities: ModelCapabilities
                get() = modelClient.capabilities

            override suspend fun stream(
                messages: List<ApiChatMessage>,
                tools: List<ToolDefinition>,
                onToken: (String) -> Unit,
                isCancelled: () -> Boolean,
                maxTokens: Int?
            ): ModelStreamResult {
                val counter = GeneratedTokenCounter()
                val tokensBeforeCall = totalTokens
                val startedAt = System.currentTimeMillis()
                activeModelStartedAt = startedAt
                try {
                    val result = modelClient.stream(
                        messages = messages,
                        tools = tools,
                        onToken = { piece ->
                            if (accountToken(piece, counter)) onToken(piece)
                        },
                        isCancelled = isCancelled,
                        maxTokens = maxTokens,
                    )
                    reconcileCall(result, counter, tokensBeforeCall)
                    return result
                } catch (e: Exception) {
                    // A cancelled/failed transport may not return usage. Keep the
                    // accepted-text estimate and mark the run as approximate.
                    reconcileCall(ModelStreamResult(), counter, tokensBeforeCall)
                    throw e
                } finally {
                    generationTimeMillis += (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
                    if (activeModelStartedAt == startedAt) activeModelStartedAt = null
                }
            }
        }

        /** Возвращает true, если компакция прервана отменой или исчерпанием budget. */
        suspend fun compactHistoryIfNeeded(): Boolean {
            if (isCancelled()) return true
            if (tokenLimitReached || tokenBudgetExhausted()) {
                markTokenLimit()
                return true
            }
            if (!config.agentEnabled) return false
            // OpenCode does not immediately compact the checkpoint it just wrote.
            // Consume one check so the rebuilt request gets a chance to run.
            if (skipAutoCompactionOnce) {
                skipAutoCompactionOnce = false
                return false
            }
            val historyForBudget = session.history()
            val capabilities = modelClient.capabilities
            val openCodeLimits = config.openCodeLimits
            val shouldCompact = if (openCodeLimits != null) {
                OpenCodeLimits.shouldCompact(
                    estimatedTokens = ContextBuilder.estimateRequestTokens(historyForBudget, tools),
                    windowTokens = capabilities.compactionWindowTokens,
                    limits = openCodeLimits,
                )
            } else {
                ContextBuilder.shouldCompact(
                    historyForBudget,
                    capabilities.contextWindowTokens,
                    capabilities.reservedOutputTokens,
                )
            }
            if (!shouldCompact) return false

            // Summary идёт напрямую через ModelClient, поэтому компакция не рекурсивна.
            sink.onStatus("Агент компактирует контекст...")
            val compaction = Compactor.compact(
                messages = historyForBudget,
                modelClient = accountingClient,
                isCancelled = { generationCancelled() },
                openCodeLimits = openCodeLimits,
            )
            // The accounting wrapper already counted accepted pieces and reconciled
            // provider usage; CompactionResult.tokensUsed is not added again.
            if (compaction.cancelled) {
                if (isCancelled()) return true
                if (tokenLimitReached || tokenBudgetExhausted()) markTokenLimit()
                return true
            }
            if (tokenLimitReached || tokenBudgetExhausted()) {
                markTokenLimit()
                return true
            }
            if (compaction.compacted) {
                session.replaceHistory(compaction.history)
                compactionApplied = true
                skipAutoCompactionOnce = true
            }
            return isCancelled()
        }

        fun publishLive(stepBuilder: StringBuilder, priorContinuationPrefix: String) {
            val activeElapsed = activeModelStartedAt?.let {
                (System.currentTimeMillis() - it).coerceAtLeast(0L)
            } ?: 0L
            val elapsedSec = (generationTimeMillis + activeElapsed) / 1000f
            val speed = if (elapsedSec > 0.05f) totalTokens / elapsedSec else 0.0f
            sink.onLiveText(
                displayText = session.stepsPrefix() + priorContinuationPrefix +
                    ThoughtParser.cleanStopTokens(stepBuilder.toString()),
                totalTokens = totalTokens,
                elapsedSeconds = elapsedSec,
                tokensPerSecond = speed
            )
        }

        /** Единая точка генерации: accounting, cancellation и live preview не дублируются. */
        suspend fun streamModel(
            messages: List<ApiChatMessage>,
            tools: List<ToolDefinition>,
            builder: StringBuilder,
            priorContinuationPrefix: String,
            outputHeadroom: Double = OpenCodeLimits.WINDOW_HEADROOM,
        ): ModelStreamResult {
            return try {
                val capabilities = modelClient.capabilities
                val maxTokens = config.openCodeLimits?.let {
                    OpenCodeLimits.outputTokenLimit(
                        contextWindowTokens = capabilities.contextLimitTokens,
                        outputTokens = capabilities.contextOutputTokens,
                        estimatedInputTokens = ContextBuilder.estimateRequestTokens(messages, tools),
                        headroom = outputHeadroom,
                    )
                }
                accountingClient.stream(
                    messages = messages,
                    tools = tools,
                    onToken = { tokenPiece ->
                        builder.append(tokenPiece)
                        publishLive(builder, priorContinuationPrefix)
                    },
                    isCancelled = { generationCancelled() },
                    maxTokens = maxTokens,
                )
            } catch (e: Exception) {
                // Некоторые клиенты бросают CancellationException при callback cancellation.
                // Пользовательскую отмену и остановку по budget обрабатывает внешний цикл.
                if (isCancelled() || tokenLimitReached || tokenBudgetExhausted()) {
                    ModelStreamResult()
                } else {
                    throw e
                }
            }
        }

        fun callSignature(call: AgentToolCall): String =
            call.tool + "\u0000" + call.args.toString()

        fun traceOutput(text: String): String {
            val limits = config.openCodeLimits
            return if (limits != null) {
                OpenCodeLimits.utf8Prefix(text, limits.toolOutputMaxBytes)
            } else {
                text.take(4_000)
            }
        }

        fun resetRepeatGuard() {
            lastCallSignature = null
            consecutiveIdenticalCalls = 0
        }

        /** Records denied calls without invoking the real tool executor. */
        fun recordDeniedCalls(
            calls: List<AgentToolCall>,
            reasoningText: String,
            modelStep: Int,
            tokens: Int?
        ): AgentToolBatchResult {
            if (calls.isEmpty()) return AgentToolBatchResult("")
            val allowedDescription = config.allowedToolNames?.sorted()?.joinToString().orEmpty()
            val observations = StringBuilder()
            for (call in calls) {
                val output = "Вызов '${call.tool}' запрещён политикой изолированной сессии " +
                    "и не был выполнен." +
                    if (allowedDescription.isNotBlank()) " Разрешены: $allowedDescription." else ""
                val result = AgentToolResult(
                    tool = call.tool,
                    ok = false,
                    summary = "Запрещено политикой: ${call.tool}",
                    output = output
                )
                session.addToolCall(call)
                session.addToolResult(result)
                session.addStep(
                    com.klischa.llmnotes.AgentStepLog(
                        index = session.steps().size + 1,
                        tool = call.tool,
                        status = "denied",
                        summary = result.summary,
                        argsPreview = AgentTools.formatArgsForDisplay(call).take(2000),
                        output = traceOutput(result.output),
                        reasoning = reasoningText,
                        tokens = tokens,
                        modelStep = modelStep,
                        tokensAreApproximate = session.tokensAreApproximate
                    )
                )
                observations.append("<tool_result tool=\"${call.tool}\" status=\"denied\">\n")
                observations.append(output)
                observations.append("\n</tool_result>\n")
            }
            return AgentToolBatchResult(observations.toString().trim())
        }

        /**
         * Проверяет пакет атомарно: при третьем подряд одинаковом вызове пакет
         * не выполняется, поэтому побочный эффект третьего вызова невозможен.
         */
        fun findRepeatedCall(calls: List<AgentToolCall>): AgentToolCall? {
            if (config.maxConsecutiveIdenticalCalls <= 0) return null
            for (call in calls) {
                val signature = callSignature(call)
                if (signature == lastCallSignature) {
                    consecutiveIdenticalCalls++
                } else {
                    lastCallSignature = signature
                    consecutiveIdenticalCalls = 1
                }
                if (consecutiveIdenticalCalls >= config.maxConsecutiveIdenticalCalls) return call
            }
            return null
        }

        // OpenCode's optional steps field is the actual run boundary. Keep the
        // legacy config.maxSteps for local/subagent runs, but do not let a caller's
        // smaller legacy value accidentally truncate a V2 run.
        val openCodeStepBudget = config.openCodeLimits?.steps
        val stepBudget = when {
            !config.agentEnabled -> config.maxSteps
            config.openCodeLimits != null -> openCodeStepBudget ?: Int.MAX_VALUE
            else -> config.maxSteps
        }
        // An unset OpenCode steps field is unbounded, not a request to allocate
        // or iterate an Int.MAX_VALUE range. Keep the sequence lazy and preserve
        // the legacy range (including its zero/negative empty-range behavior).
        val stepSequence = if (config.agentEnabled && config.openCodeLimits != null &&
            openCodeStepBudget == null
        ) {
            generateSequence(1) { current ->
                if (current == Int.MAX_VALUE) null else current + 1
            }
        } else {
            (1..stepBudget).asSequence()
        }

        for (step in stepSequence) {
            if (compactHistoryIfNeeded()) break

            // Compaction has its own model calls; only tokens from this model turn
            // are attributed to the tool calls produced by that turn.
            val tokensBeforeModelStep = totalTokens
            val modelStepStartedAt = System.currentTimeMillis()
            val stepBuilder = StringBuilder()
            val priorContinuationPrefix = if (accumulatedAnswerParts.isNotEmpty()) {
                accumulatedAnswerParts.toString() + "\n"
            } else ""

            // onToken передаётся внутри streamModel явно, чтобы trailing lambda
            // не привязалась к isCancelled.
            val openCodeLastStep = OpenCodeLimits.isLastStep(step, openCodeStepBudget)
            val requestMessages = if (openCodeLastStep) {
                session.history() + ApiChatMessage("assistant", OpenCodeLimits.LAST_STEP_PROMPT)
            } else {
                session.history()
            }
            // OpenCode still advertises tools on the last step; its execution
            // boundary rejects calls instead. Keep the schemas and disable the
            // executor below, just like the runner's lastStep flag.
            val requestTools = tools
            val outcome = streamModel(
                messages = requestMessages,
                tools = requestTools,
                builder = stepBuilder,
                priorContinuationPrefix = priorContinuationPrefix
            )
            val modelStepTokens = (totalTokens - tokensBeforeModelStep).coerceAtLeast(0)
            val modelStepDurationMs = System.currentTimeMillis() - modelStepStartedAt

            if (isCancelled()) break

            val stepRaw = ThoughtParser.cleanStopTokens(stepBuilder.toString())
            finalStepText = if (priorContinuationPrefix.isNotEmpty()) {
                priorContinuationPrefix + stepRaw
            } else {
                stepRaw
            }
            if (tokenLimitReached || tokenBudgetExhausted()) {
                markTokenLimit()
                break
            }

            val extraction = if (config.toolExecutionEnabled && !isCancelled() && !openCodeLastStep) {
                AgentTools.extractToolCallsDetailed(stepRaw)
            } else {
                com.klischa.llmnotes.ToolCallExtraction(emptyList())
            }
            // Native tool_calls are authoritative; textual <tool_call> is the
            // fallback. PLAN never enters either path, even if a provider returns
            // an unsolicited native call.
            val toolCalls = if (!config.toolExecutionEnabled || isCancelled() || openCodeLastStep) {
                emptyList()
            } else when {
                config.supportsNativeToolCalls && outcome.nativeToolCalls.isNotEmpty() ->
                    outcome.nativeToolCalls
                extraction.calls.isNotEmpty() -> extraction.calls
                else -> emptyList()
            }
            // Keep denied calls visible to the model and trace, but never pass
            // them to an executor. This is important for restricted subagents.
            val allowedToolCalls = toolCalls.filter { config.allowsTool(it.tool) }
            val deniedToolCalls = toolCalls.filterNot { config.allowsTool(it.tool) }

            val parsedStepForTrace = ThoughtParser.parse(stepRaw, isStreaming = false)
            val stepReasoning = parsedStepForTrace.thinkingText.orEmpty()
            if (config.agentEnabled) {
                val modelSummary = if (toolCalls.isEmpty()) {
                    "Модельный шаг $step: ответ получен"
                } else {
                    "Модельный шаг $step: ${toolCalls.size} вызов(ов) инструмента"
                }
                session.addStep(
                    com.klischa.llmnotes.AgentStepLog(
                        index = session.steps().size + 1,
                        tool = "model",
                        status = "ok",
                        summary = modelSummary,
                        output = traceOutput(parsedStepForTrace.answerText.ifBlank { stepRaw }),
                        durationMs = modelStepDurationMs,
                        reasoning = stepReasoning,
                        tokens = modelStepTokens,
                        modelStep = step,
                        tokensAreApproximate = session.tokensAreApproximate
                    )
                )
            }

            if (toolCalls.isNotEmpty()) {
                consecutiveRecoveries = 0
                accumulatedAnswerParts = StringBuilder()
                val deniedBatch = recordDeniedCalls(
                    calls = deniedToolCalls,
                    reasoningText = stepReasoning,
                    modelStep = step,
                    tokens = modelStepTokens
                )

                val repeatedCall = findRepeatedCall(toolCalls)
                if (repeatedCall != null) {
                    stopReason = AgentStopReason.REPEATED_CALL
                    sink.onStatus(
                        "Агент остановлен: одинаковый вызов '${repeatedCall.tool}' повторяется подряд..."
                    )
                    break
                }

                if (step < stepBudget) {
                    val executedBatch = if (allowedToolCalls.isEmpty()) {
                        AgentToolBatchResult("")
                    } else {
                        try {
                            if (config.toolTimeoutMs > 0 && toolExecutor.timeoutIncludesApproval) {
                                withTimeoutOrNull(config.toolTimeoutMs) {
                                    toolExecutor.executeBatch(
                                        calls = allowedToolCalls,
                                        reasoningText = stepReasoning,
                                        isCancelled = isCancelled,
                                        modelStep = step,
                                        tokens = modelStepTokens
                                    )
                                }
                            } else {
                                toolExecutor.executeBatch(
                                    calls = allowedToolCalls,
                                    reasoningText = stepReasoning,
                                    isCancelled = isCancelled,
                                    modelStep = step,
                                    tokens = modelStepTokens
                                )
                            }
                        } catch (e: TimeoutCancellationException) {
                            if (isCancelled()) throw e
                            null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (isCancelled()) throw e
                            AgentToolBatchResult(
                                observation = toolErrorObservation(
                                    allowedToolCalls,
                                    e.message ?: e.javaClass.simpleName
                                )
                            )
                        }
                    }
                    val completedBatch = executedBatch ?: if (allowedToolCalls.isEmpty()) {
                        AgentToolBatchResult("")
                    } else {
                        AgentToolBatchResult(
                            observation = toolErrorObservation(
                                allowedToolCalls,
                                "Таймаут выполнения batch инструментов"
                            )
                        )
                    }
                    val batch = AgentToolBatchResult(
                        observation = listOf(deniedBatch.observation, completedBatch.observation)
                            .filter { it.isNotBlank() }
                            .joinToString("\n"),
                        imageDataUrls = completedBatch.imageDataUrls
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
                    val observation = config.openCodeLimits?.let { limits ->
                        ContextBuilder.truncateToolObservationsWithOpenCode(batch.observation, limits)
                    } ?: run {
                        val observationLimit = config.observationMaxChars
                            ?: ContextBuilder.DEFAULT_TOOL_RESULT_MAX_CHARS
                        ContextBuilder.truncateToolObservations(batch.observation, observationLimit)
                    }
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

                stopReason = AgentStopReason.STEP_LIMIT
                if (!config.summarizeOnStepLimit) break

                // Достигнут лимит шагов — просим модель подвести итог вместо резкого обрыва.
                session.addHistory(
                    ApiChatMessage(
                        "assistant",
                        AgentTools.buildAssistantTurnForHistory(stepRaw, toolCalls)
                    )
                )
                session.addHistory(ApiChatMessage("user", config.stepLimitPrompt(stepBudget)))
                if (compactHistoryIfNeeded()) break
                sink.onStatus("Агент формирует итог...")
                val summaryBuilder = StringBuilder()
                val summaryTokensBefore = totalTokens
                val summaryStartedAt = System.currentTimeMillis()
                streamModel(
                    messages = session.history(),
                    tools = emptyList(),
                    builder = summaryBuilder,
                    priorContinuationPrefix = "",
                    outputHeadroom = 0.0,
                )
                val summaryTokens = (totalTokens - summaryTokensBefore).coerceAtLeast(0)
                val summaryDurationMs = System.currentTimeMillis() - summaryStartedAt
                finalStepText = ThoughtParser.cleanStopTokens(summaryBuilder.toString())
                if (isCancelled()) break
                if (tokenLimitReached || tokenBudgetExhausted()) {
                    markTokenLimit()
                    break
                }
                if (config.agentEnabled) {
                    session.addStep(
                        com.klischa.llmnotes.AgentStepLog(
                            index = session.steps().size + 1,
                            tool = "model",
                            status = "ok",
                            summary = "Итоговый summary после лимита шагов ($step)",
                            output = traceOutput(finalStepText),
                            durationMs = summaryDurationMs,
                            tokens = summaryTokens,
                            modelStep = step,
                            tokensAreApproximate = session.tokensAreApproximate
                        )
                    )
                }
                break
            }

            // Между tool call шагами не должно быть «пустого» шага: иначе одинаковые
            // вызовы формально не считаются consecutive.
            resetRepeatGuard()

            // Инструменты не извлечены — проверяем, не произошла ли ложная остановка
            // (битый <tool_call>, пустой ответ после </think> или обрыв по length).
            if (config.agentEnabled && !isCancelled() && step < stepBudget) {
                val parsedStep = parsedStepForTrace

                if (config.toolExecutionEnabled && extraction.hadMalformedAttempt &&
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
                    val recoveryPrompt = if (config.executionMode == AgentExecutionMode.PLAN) {
                        "Ответ получился пустым. Дай пошаговый план с рисками и ожидаемыми результатами. " +
                            "Не вызывай инструменты и не выполняй действия."
                    } else {
                        config.blankPrompt(outcome.finishReason)
                    }
                    session.addHistory(ApiChatMessage("user", recoveryPrompt))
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

            if (step >= stepBudget && stopReason == null) {
                val parsedFinal = ThoughtParser.parse(stepRaw, isStreaming = false)
                if (extraction.hadMalformedAttempt || parsedFinal.answerText.isBlank()) {
                    stopReason = AgentStopReason.STEP_LIMIT
                }
            }
            break
        }
        if (stepBudget <= 0 && stopReason == null) {
            stopReason = AgentStopReason.STEP_LIMIT
        }

        val cancelled = isCancelled()
        val cleanFinalText = AgentTools.stripToolCallBlocks(finalStepText)
        val fallbackText = if (!cancelled && cleanFinalText.isBlank()) {
            when (stopReason) {
                AgentStopReason.STEP_LIMIT -> "⚠️ Достигнут лимит шагов агента; запуск остановлен."
                AgentStopReason.TOKEN_LIMIT -> "⚠️ Достигнут лимит токенов агента; запуск остановлен."
                AgentStopReason.REPEATED_CALL -> "⚠️ Остановлено: одинаковый вызов инструмента повторяется подряд."
                null -> ""
            }
        } else {
            ""
        }
        return AgentRunResult(
            finalText = session.stepsPrefix() + cleanFinalText.ifBlank { fallbackText },
            totalTokens = totalTokens,
            steps = session.steps(),
            cancelled = cancelled,
            stopReason = if (cancelled) null else stopReason,
            compactionApplied = compactionApplied,
            tokensAreApproximate = hasApproximateTokenCount,
            generationTimeSeconds = generationTimeMillis / 1000f
        )
    }

    /** Ошибка executor становится наблюдением, чтобы модель могла скорректировать следующий шаг. */
    private fun toolErrorObservation(calls: List<AgentToolCall>, error: String): String {
        val message = error.trim().take(1_200).ifBlank { "Неизвестная ошибка инструмента" }
        return calls.joinToString("\n") { call ->
            "<tool_result tool=\"${call.tool}\" status=\"error\">\n" +
                "[Ошибка инструмента] $message\n" +
                "</tool_result>"
        }
    }
}

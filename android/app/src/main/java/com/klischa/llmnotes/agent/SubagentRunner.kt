package com.klischa.llmnotes.agent

import android.content.Context
import com.klischa.llmnotes.AgentSkill
import com.klischa.llmnotes.AgentStepLog
import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.AgentToolResult
import com.klischa.llmnotes.AgentTools
import com.klischa.llmnotes.McpManager
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.llm.ModelClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs a small, isolated agent session for a delegated task.
 *
 * The parent session remains the owner of approvals and mutable tools. A subagent can
 * read files and read-only MCP tools, but cannot write, run commands, browse actions,
 * change todos, or delegate again. Each subagent has its own token/step budget.
 */
object SubagentRunner {
    private const val MAX_SUBAGENT_STEPS = 3
    private const val SUBAGENT_RUN_TIMEOUT_MS = 60_000L
    private const val SUBAGENT_TOOL_TIMEOUT_MS = 15_000L
    private val READ_ONLY_TOOLS = setOf("list_dir", "read_file", "search_files", "file_info")

    suspend fun run(
        context: Context,
        modelClient: ModelClient,
        task: String,
        skillId: String = "",
        contextPreview: String = "",
        skills: List<AgentSkill> = emptyList(),
        chatId: String = "",
        isCancelled: () -> Boolean = { false }
    ): AgentToolResult {
        val cleanTask = task.trim()
        if (cleanTask.isBlank()) {
            return AgentToolResult(
                tool = "delegate_task",
                ok = false,
                summary = "Делегирование не выполнено",
                output = "В аргументе task должен быть непустой текст задания."
            )
        }

        val selectedSkill = skills.firstOrNull { skill ->
            skill.enabled && (
                skill.id == skillId || skill.slug == skillId || skill.name.equals(skillId, ignoreCase = true)
                )
        }
        val session = AgentSession()
        val executor = ReadOnlySubagentExecutor(context, chatId, session, isCancelled)
        val capabilities = modelClient.capabilities
        val config = AgentEngineConfig(
            maxSteps = MAX_SUBAGENT_STEPS,
            maxConsecutiveRecoveries = 1,
            agentEnabled = true,
            planOnlyMode = false,
            executionMode = AgentExecutionMode.BUILD,
            supportsNativeToolCalls = capabilities.supportsNativeToolCalls,
            supportsLengthContinuation = false,
            summarizeOnStepLimit = false,
            observationMaxChars = 4000,
            supportsVision = false,
            notifyObservationStep = false,
            maxTokens = 1024,
            maxConsecutiveIdenticalCalls = 2,
            toolTimeoutMs = SUBAGENT_TOOL_TIMEOUT_MS,
            allowedToolNames = READ_ONLY_TOOLS
        )
        val skillBlock = selectedSkill?.let {
            "Специализация субагента: ${it.name}\n${it.description}\n${it.instructions}"
        } ?: "Ты общий субагент. Выполни переданное задание аккуратно и верни краткий результат."
        val readOnlyMcpTools = McpManager.getCachedTools(context).filter { it.readOnly }
        val systemPrompt = listOf(
            "Ты изолированный субагент родительского агента. Работай только с read-only инструментами. " +
                "Не изменяй файлы, todo, браузер, Termux и не вызывай delegate_task.",
            skillBlock,
            McpManager.promptForTools(readOnlyMcpTools),
            "Если нужного read-only инструмента нет, сообщи об этом родителю вместо выполнения действия."
        ).filter { it.isNotBlank() }.joinToString("\n\n")
        val userPrompt = buildString {
            append(cleanTask)
            if (contextPreview.isNotBlank()) {
                append("\n\nКонтекст родительского агента:\n")
                append(contextPreview.take(2000))
            }
        }

        return try {
            val result = withTimeoutOrNull(SUBAGENT_RUN_TIMEOUT_MS) {
                AgentEngine.run(
                    session = session,
                    initialHistory = listOf(
                        ApiChatMessage("system", systemPrompt),
                        ApiChatMessage("user", userPrompt)
                    ),
                    modelClient = modelClient,
                    toolExecutor = executor,
                    config = config,
                    isCancelled = isCancelled,
                    sink = NoopAgentEventSink
                )
            } ?: return AgentToolResult(
                tool = "delegate_task",
                ok = false,
                summary = "Субагент превысил лимит времени",
                output = "Субагент не завершился за ${SUBAGENT_RUN_TIMEOUT_MS / 1000} с."
            )

            val answer = ThoughtParser.parse(result.finalText, isStreaming = false).answerText
                .ifBlank { result.finalText }
                .ifBlank { "Субагент завершился без итогового текста." }
            val actions = result.steps.count { it.tool != "model" }
            AgentToolResult(
                tool = "delegate_task",
                ok = !result.cancelled && answer.isNotBlank(),
                summary = "Субагент ${selectedSkill?.name ?: "общий"}: $actions действий, ${result.totalTokens} токенов",
                output = answer.take(4000)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AgentToolResult(
                tool = "delegate_task",
                ok = false,
                summary = "Ошибка субагента: ${e.message}",
                output = "Не удалось выполнить делегирование: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    private object NoopAgentEventSink : AgentEventSink {
        override fun onLiveText(
            displayText: String,
            totalTokens: Int,
            elapsedSeconds: Float,
            tokensPerSecond: Float
        ) = Unit

        override fun onStatus(message: String) = Unit
    }

    /** Executes only read-only tools and records the subagent's own trace in its session. */
    private class ReadOnlySubagentExecutor(
        private val context: Context,
        private val chatId: String,
        private val session: AgentSession,
        private val isCancelled: () -> Boolean
    ) : AgentToolExecutor {
        override val timeoutIncludesApproval: Boolean get() = false

        override suspend fun executeBatch(
            calls: List<AgentToolCall>,
            reasoningText: String,
            isCancelled: () -> Boolean,
            modelStep: Int,
            tokens: Int?
        ): AgentToolBatchResult {
            val observations = StringBuilder()
            for (call in calls) {
                if (isCancelled()) break
                session.addToolCall(call)
                val allowed = isAllowed(call)
                val startedAt = System.currentTimeMillis()
                val result = if (!allowed) {
                    AgentToolResult(
                        tool = call.tool,
                        ok = false,
                        summary = "Субагенту запрещено изменять состояние",
                        output = "Разрешены только read-only инструменты: ${READ_ONLY_TOOLS.joinToString()} и read-only MCP."
                    )
                } else {
                    val executed = try {
                        withTimeoutOrNull(SUBAGENT_TOOL_TIMEOUT_MS) {
                            AgentTools.execute(context, call, chatId = chatId)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AgentToolResult(
                            tool = call.tool,
                            ok = false,
                            summary = "Ошибка ${call.tool}: ${e.message}",
                            output = "Ошибка субагента: ${e.message ?: e.javaClass.simpleName}"
                        )
                    }
                    executed ?: AgentToolResult(
                        tool = call.tool,
                        ok = false,
                        summary = "Таймаут ${call.tool}",
                        output = "Инструмент субагента не завершился за ${SUBAGENT_TOOL_TIMEOUT_MS / 1000} с."
                    )
                }
                val elapsed = System.currentTimeMillis() - startedAt
                session.addToolResult(result)
                session.addStep(
                    AgentStepLog(
                        index = session.steps().size + 1,
                        tool = call.tool,
                        status = if (!allowed) "denied" else if (result.ok) "ok" else "error",
                        summary = result.summary,
                        argsPreview = call.args.toString().take(2000),
                        output = result.output.take(4000),
                        durationMs = elapsed,
                        reasoning = reasoningText,
                        tokens = tokens,
                        modelStep = modelStep
                    )
                )
                observations.append(
                    "<tool_result tool=\"${call.tool}\" status=\"${if (!allowed) "denied" else if (result.ok) "ok" else "error"}\">\n" +
                        result.output + "\n</tool_result>\n"
                )
            }
            return AgentToolBatchResult(observations.toString().trim())
        }

        private fun isAllowed(call: AgentToolCall): Boolean = when (call.tool) {
            "mcp_call" -> McpManager.isReadOnly(
                call.args.optString("server_id"),
                call.args.optString("tool")
            )
            else -> ToolRegistry.riskOf(call.tool) == ToolRisk.READ_ONLY && call.tool in READ_ONLY_TOOLS
        }
    }
}

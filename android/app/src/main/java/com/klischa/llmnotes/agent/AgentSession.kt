package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentStepLog
import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.AgentToolResult
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.api.ApiChatMessage

/**
 * Потокобезопасное состояние одного запуска агента (Этап 0).
 *
 * Сессия не владеет жизненным циклом LLM и инструментов: она только фиксирует
 * события и возвращает неизменяемые снимки для UI, логирования или сохранения.
 *
 * В отличие от прежнего плоского списка сообщений в SQLite, сессия теперь хранит
 * и историю диалога в формате [ApiChatMessage] (общая для облачного и локального
 * контуров) и счётчики использования. Todo и персистентность сессии — Этап 3.
 */
class AgentSession {
    private val lock = Any()
    private val stepLog = ArrayList<AgentStepLog>()
    private val toolCalls = ArrayList<AgentToolCall>()
    private val toolResults = ArrayList<AgentToolResult>()
    private val history = ArrayList<ApiChatMessage>()
    private var totalTokens = 0

    val startedAtMillis: Long = System.currentTimeMillis()

    fun addStep(step: AgentStepLog) {
        synchronized(lock) {
            stepLog += step
        }
    }

    fun addToolCall(call: AgentToolCall) {
        synchronized(lock) {
            toolCalls += call
        }
    }

    fun addToolResult(result: AgentToolResult) {
        synchronized(lock) {
            toolResults += result
        }
    }

    fun steps(): List<AgentStepLog> = synchronized(lock) {
        stepLog.toList()
    }

    fun calls(): List<AgentToolCall> = synchronized(lock) {
        toolCalls.toList()
    }

    fun results(): List<AgentToolResult> = synchronized(lock) {
        toolResults.toList()
    }

    /** Снимок истории диалога, которую [AgentEngine] отправляет источнику шагов. */
    fun history(): List<ApiChatMessage> = synchronized(lock) {
        history.toList()
    }

    /** Заменяет начальную историю (системный промпт, прошлые реплики, текущее сообщение). */
    fun initHistory(messages: List<ApiChatMessage>) {
        synchronized(lock) {
            history.clear()
            history.addAll(messages)
        }
    }

    fun addHistory(message: ApiChatMessage) {
        synchronized(lock) {
            history += message
        }
    }

    fun addTokens(count: Int) {
        if (count <= 0) return
        synchronized(lock) {
            totalTokens += count
        }
    }

    val totalTokensCount: Int
        get() = synchronized(lock) { totalTokens }

    /** Префикс `<agent_steps_json>` для отображения/сохранения, как раньше в ViewModel. */
    fun stepsPrefix(): String = ThoughtParser.encodeAgentSteps(steps())

    fun clear() {
        synchronized(lock) {
            stepLog.clear()
            toolCalls.clear()
            toolResults.clear()
            history.clear()
            totalTokens = 0
        }
    }

    val stepCount: Int
        get() = synchronized(lock) { stepLog.size }

    val isEmpty: Boolean
        get() = synchronized(lock) {
            stepLog.isEmpty() && toolCalls.isEmpty() && toolResults.isEmpty()
        }
}

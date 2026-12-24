package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentStepLog
import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.AgentToolResult

/**
 * Потокобезопасное состояние одного запуска агента.
 *
 * Сессия не владеет жизненным циклом LLM и инструментов: она только фиксирует
 * события и возвращает неизменяемые снимки для UI, логирования или сохранения.
 */
class AgentSession {
    private val lock = Any()
    private val stepLog = ArrayList<AgentStepLog>()
    private val toolCalls = ArrayList<AgentToolCall>()
    private val toolResults = ArrayList<AgentToolResult>()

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

    fun clear() {
        synchronized(lock) {
            stepLog.clear()
            toolCalls.clear()
            toolResults.clear()
        }
    }

    val stepCount: Int
        get() = synchronized(lock) { stepLog.size }

    val isEmpty: Boolean
        get() = synchronized(lock) {
            stepLog.isEmpty() && toolCalls.isEmpty() && toolResults.isEmpty()
        }
}

package com.klischa.llmnotes.agent

import com.klischa.llmnotes.AgentStepLog
import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.AgentToolResult
import com.klischa.llmnotes.ThoughtParser
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.data.TodoItem

/**
 * Потокобезопасное состояние одного запуска агента (Этап 0).
 *
 * Сессия не владеет жизненным циклом LLM и инструментов: она только фиксирует
 * события и возвращает неизменяемые снимки для UI, логирования или сохранения.
 *
 * В отличие от прежнего плоского списка сообщений в SQLite, сессия теперь хранит
 * и историю диалога в формате [ApiChatMessage] (общая для облачного и локального
 * контуров), счётчики использования и список задач. Персистентность todo
 * находится в ChatDatabaseHelper, а здесь хранится рабочий снимок для цикла.
 */
class AgentSession {
    private val lock = Any()
    private val stepLog = ArrayList<AgentStepLog>()
    private val toolCalls = ArrayList<AgentToolCall>()
    private val toolResults = ArrayList<AgentToolResult>()
    private val history = ArrayList<ApiChatMessage>()
    private val todos = ArrayList<TodoItem>()
    private var totalTokens = 0
    private var tokenCountApproximate = true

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

    /** Заменяет историю после компакции, сохраняя todo, шаги и счётчики. */
    fun replaceHistory(messages: List<ApiChatMessage>) {
        synchronized(lock) {
            history.clear()
            history.addAll(messages)
        }
    }

    /** Начальный снимок задач; системный блок уже собран вызывающей стороной. */
    fun initTodos(items: List<TodoItem>) {
        synchronized(lock) {
            todos.clear()
            todos.addAll(items)
        }
    }

    /**
     * Обновляет задачи и тот же системный блок в истории, чтобы следующий шаг
     * модели видел актуальный план, а не список до todo_write.
     */
    fun setTodos(items: List<TodoItem>) {
        synchronized(lock) {
            todos.clear()
            todos.addAll(items)
            val systemIndex = history.indexOfLast {
                it.role == "system" && it.content.contains(TodoPrompt.START_MARKER)
            }
            if (systemIndex >= 0) {
                val systemMessage = history[systemIndex]
                history[systemIndex] = systemMessage.copy(
                    content = TodoPrompt.replace(systemMessage.content, items)
                )
            }
        }
    }

    fun todos(): List<TodoItem> = synchronized(lock) {
        todos.toList()
    }

    fun addTokens(count: Int) {
        if (count <= 0) return
        adjustTokens(count)
    }

    /** Applies a signed correction when an exact count replaces a live estimate. */
    fun adjustTokens(delta: Int) {
        if (delta == 0) return
        synchronized(lock) {
            totalTokens = (totalTokens.toLong() + delta)
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
        }
    }

    val totalTokensCount: Int
        get() = synchronized(lock) { totalTokens }

    val tokensAreApproximate: Boolean
        get() = synchronized(lock) { tokenCountApproximate }

    fun setTokensAreApproximate(value: Boolean) {
        synchronized(lock) {
            tokenCountApproximate = value
        }
    }

    /** Префикс `<agent_steps_json>` для отображения/сохранения, как раньше в ViewModel. */
    fun stepsPrefix(): String = ThoughtParser.encodeAgentSteps(steps())

    fun clear() {
        synchronized(lock) {
            stepLog.clear()
            toolCalls.clear()
            toolResults.clear()
            history.clear()
            todos.clear()
            totalTokens = 0
            tokenCountApproximate = true
        }
    }

    val stepCount: Int
        get() = synchronized(lock) { stepLog.size }

    val isEmpty: Boolean
        get() = synchronized(lock) {
            stepLog.isEmpty() && toolCalls.isEmpty() && toolResults.isEmpty() && todos.isEmpty()
        }
}

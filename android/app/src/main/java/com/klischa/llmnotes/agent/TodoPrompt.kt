package com.klischa.llmnotes.agent

import com.klischa.llmnotes.data.TodoItem
import com.klischa.llmnotes.data.TodoStatus

/** Системный блок с актуальным списком задач. Маркеры позволяют обновлять его в истории. */
object TodoPrompt {
    const val START_MARKER = "<current_todo_list>"
    const val END_MARKER = "</current_todo_list>"

    fun section(items: List<TodoItem>): String = buildString {
        append(START_MARKER).append('\n')
        append("Текущий список задач агента (обновляется только инструментом todo_write):\n")
        if (items.isEmpty()) {
            append("Задач пока нет.\n")
        } else {
            items.forEachIndexed { index, item ->
                val mark = when (item.status) {
                    TodoStatus.PENDING -> "[ ]"
                    TodoStatus.IN_PROGRESS -> "[~]"
                    TodoStatus.DONE -> "[x]"
                }
                val title = item.title.replace(Regex("\\s+"), " ").trim()
                append("${index + 1}. $mark $title\n")
            }
        }
        append("При изменении списка вызови todo_write с ПОЛНЫМ новым списком; не копируй этот блок в ответ.\n")
        append(END_MARKER)
    }

    /** Заменяет существующий блок в системном промпте, не добавляя его в обычный чат. */
    fun replace(prompt: String, items: List<TodoItem>): String {
        val start = prompt.indexOf(START_MARKER)
        if (start < 0) return prompt
        val end = prompt.indexOf(END_MARKER, start + START_MARKER.length)
        if (end < 0) return prompt
        return prompt.replaceRange(start, end + END_MARKER.length, section(items))
    }
}

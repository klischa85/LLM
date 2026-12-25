package com.klischa.llmnotes.data

/** Состояние одного элемента списка задач агента. */
enum class TodoStatus(val wireValue: String) {
    PENDING("pending"),
    IN_PROGRESS("in_progress"),
    DONE("done");

    companion object {
        fun fromWire(value: String): TodoStatus? {
            val normalized = value.trim().lowercase().replace('-', '_')
            return values().firstOrNull { it.wireValue == normalized }
                ?: when (normalized) {
                    "todo", "not_started" -> PENDING
                    "active", "inprogress" -> IN_PROGRESS
                    "completed", "complete" -> DONE
                    else -> null
                }
        }
    }
}

/** Элемент персистентного списка задач конкретного чата. */
data class TodoItem(
    val id: String,
    val title: String,
    val status: TodoStatus = TodoStatus.PENDING,
    val position: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
)

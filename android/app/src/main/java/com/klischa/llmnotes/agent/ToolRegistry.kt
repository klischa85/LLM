package com.klischa.llmnotes.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Класс риска инструмента (Этап 2). Подтверждения в [com.klischa.llmnotes.AgentTools.needsConfirmation]
 * опираются на него; [ToolRisk.UNKNOWN] — для инструментов вне реестра (всегда спрашивать).
 */
enum class ToolRisk {
    /** Только чтение: файлы, поиск, браузерные чтения. */
    READ_ONLY,
    /** Изменяет файлы/состояние, но обратимо. */
    WRITE,
    /** Удаление и прочие необратимые действия. */
    DESTRUCTIVE,
    /** Выполнение произвольных команд. */
    COMMAND,
    /** Действия в браузере (клик, ввод, JS). */
    BROWSER,
    /** MCP-вызов: риск уточняется по readOnlyHint сервера. */
    MCP,
    UNKNOWN
}

/**
 * Самодостаточное описание инструмента (Этап 2): имя, описание, JSON Schema
 * параметров и класс риска. Используется для нативного `tools` в OpenAI-запросе,
 * для генерации списка инструментов в системном промпте и для решений о рисках.
 * `mcp_call` в реестре нет: его инструменты динамические (см. McpManager).
 */
data class ToolDefinition(
    val name: String,
    val description: String,
    /** JSON Schema: `{"type": "object", "properties": {...}}`. */
    val parameters: JSONObject,
    val required: List<String> = emptyList(),
    val risk: ToolRisk,
    /** Пример `args` для системного промпта текстового протокола. */
    val exampleArgs: JSONObject = JSONObject()
)

object ToolRegistry {

    val all: List<ToolDefinition> = listOf(
        ToolDefinition(
            name = "list_dir",
            description = "Список файлов и папок в каталоге смартфона.",
            parameters = schema(
                mapOf(
                    "path" to str("Путь к каталогу, напр. /sdcard/Download"),
                    "recursive" to bool("Рекурсивно листы подкаталогов", false),
                    "max_entries" to int("Максимум записей", 100)
                ),
                required = listOf("path")
            ),
            required = listOf("path"),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply {
                put("path", "/sdcard/Download"); put("recursive", false); put("max_entries", 100)
            }
        ),
        ToolDefinition(
            name = "read_file",
            description = "Чтение файла: текст с нумерацией строк, а также PDF/DOCX/XLSX/ZIP/изображения.",
            parameters = schema(
                mapOf(
                    "path" to str("Путь к файлу"),
                    "offset" to int("Номер первой строки (с 1)", 1),
                    "limit" to int("Сколько строк прочитать", 200)
                ),
                required = listOf("path")
            ),
            required = listOf("path"),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply {
                put("path", "/sdcard/Documents/note.txt"); put("offset", 1); put("limit", 200)
            }
        ),
        ToolDefinition(
            name = "search_files",
            description = "Поиск файлов по имени и (опционально) по содержимому.",
            parameters = schema(
                mapOf(
                    "path" to str("Корневой каталог поиска"),
                    "query" to str("Что искать"),
                    "content_search" to bool("Искать также внутри текстовых файлов", false)
                ),
                required = listOf("path", "query")
            ),
            required = listOf("path", "query"),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply {
                put("path", "/sdcard/Documents"); put("query", "отчет"); put("content_search", false)
            }
        ),
        ToolDefinition(
            name = "file_info",
            description = "Размер, дата изменения и тип файла.",
            parameters = schema(mapOf("path" to str("Путь к файлу")), required = listOf("path")),
            required = listOf("path"),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply { put("path", "/sdcard/Download/file.txt") }
        ),
        ToolDefinition(
            name = "todo_write",
            description = "Заменить текущий список задач чата полным списком. Используй для планирования и смены статусов; каждый элемент имеет title и необязательные id/status.",
            parameters = schema(
                mapOf(
                    "todos" to JSONObject().apply {
                        put("type", "array")
                        put("description", "Полный новый список задач в желаемом порядке")
                        put(
                            "items",
                            JSONObject().apply {
                                put("type", "object")
                                put(
                                    "properties",
                                    JSONObject().apply {
                                        put("id", str("Стабильный ID элемента; если не указан, создаётся автоматически"))
                                        put("title", str("Краткое описание задачи"))
                                        put(
                                            "status",
                                            enumStr(
                                                "Статус задачи",
                                                listOf("pending", "in_progress", "done"),
                                                "pending"
                                            )
                                        )
                                    }
                                )
                                put("required", JSONArray(listOf("title")))
                                put("additionalProperties", false)
                            }
                        )
                    }
                ),
                required = listOf("todos")
            ),
            required = listOf("todos"),
            risk = ToolRisk.WRITE,
            exampleArgs = JSONObject().apply {
                put(
                    "todos",
                    JSONArray().put(
                        JSONObject().apply {
                            put("id", "task-1")
                            put("title", "Проверить файл")
                            put("status", "in_progress")
                        }
                    )
                )
            }
        ),
        ToolDefinition(
            name = "delegate_task",
            description = "Запустить изолированного субагента для специализированной read-only работы. Требует подтверждения; субагент не может изменять файлы, todo, браузер или Termux.",
            parameters = schema(
                mapOf(
                    "task" to str("Подробное задание для субагента"),
                    "skill_id" to str("Необязательный ID или slug активного skill для специализации"),
                    "context" to str("Необязательный контекст родительского агента")
                ),
                required = listOf("task")
            ),
            required = listOf("task"),
            risk = ToolRisk.UNKNOWN,
            exampleArgs = JSONObject().apply {
                put("task", "Проанализируй указанный файл и верни краткий отчёт")
                put("skill_id", "builtin_doc_analyst")
            }
        ),
        ToolDefinition(
            name = "mkdir",
            description = "Создать папку (включая вложенные).",
            parameters = schema(mapOf("path" to str("Путь новой папки")), required = listOf("path")),
            required = listOf("path"),
            risk = ToolRisk.WRITE,
            exampleArgs = JSONObject().apply { put("path", "/sdcard/Documents/MyProject") }
        ),
        ToolDefinition(
            name = "write_file",
            description = "Создать новый файл или перезаписать существующий.",
            parameters = schema(
                mapOf(
                    "path" to str("Путь к файлу"),
                    "content" to str("Полное содержимое файла")
                ),
                required = listOf("path", "content")
            ),
            required = listOf("path", "content"),
            risk = ToolRisk.WRITE,
            exampleArgs = JSONObject().apply {
                put("path", "/sdcard/Documents/hello.txt"); put("content", "Текст файла")
            }
        ),
        ToolDefinition(
            name = "edit_file",
            description = "Точечная замена фрагмента внутри существующего файла.",
            parameters = schema(
                mapOf(
                    "path" to str("Путь к файлу"),
                    "old_text" to str("Точный фрагмент для замены"),
                    "new_text" to str("Новый фрагмент"),
                    "replace_all" to bool("Заменить все вхождения", false)
                ),
                required = listOf("path", "old_text", "new_text")
            ),
            required = listOf("path", "old_text", "new_text"),
            risk = ToolRisk.WRITE,
            exampleArgs = JSONObject().apply {
                put("path", "/sdcard/Documents/hello.txt")
                put("old_text", "старый текст"); put("new_text", "новый текст"); put("replace_all", false)
            }
        ),
        ToolDefinition(
            name = "move_file",
            description = "Переименовать или переместить файл/папку.",
            parameters = schema(
                mapOf(
                    "source" to str("Текущий путь"),
                    "destination" to str("Новый путь")
                ),
                required = listOf("source", "destination")
            ),
            required = listOf("source", "destination"),
            risk = ToolRisk.WRITE,
            exampleArgs = JSONObject().apply {
                put("source", "/sdcard/Download/a.txt"); put("destination", "/sdcard/Documents/a.txt")
            }
        ),
        ToolDefinition(
            name = "delete_file",
            description = "Удалить файл или папку (необратимо).",
            parameters = schema(
                mapOf(
                    "path" to str("Путь к файлу или папке"),
                    "recursive" to bool("Удалять папку вместе с содержимым", false)
                ),
                required = listOf("path")
            ),
            required = listOf("path"),
            risk = ToolRisk.DESTRUCTIVE,
            exampleArgs = JSONObject().apply {
                put("path", "/sdcard/Download/temp.txt"); put("recursive", false)
            }
        ),
        ToolDefinition(
            name = "run_termux",
            description = "Выполнить команду bash/python/git/cli в Termux (возвращает exitCode, stdout, stderr).",
            parameters = schema(
                mapOf(
                    "command" to str("Команда для выполнения"),
                    "workdir" to str("Рабочий каталог"),
                    "timeout_sec" to int("Таймаут в секундах (5–180)", 35)
                ),
                required = listOf("command")
            ),
            required = listOf("command"),
            risk = ToolRisk.COMMAND,
            exampleArgs = JSONObject().apply {
                put("command", "python3 --version && ls -la")
                put("workdir", "/storage/emulated/0"); put("timeout_sec", 35)
            }
        ),
        ToolDefinition(
            name = "browser_search",
            description = "Поиск в интернете (DuckDuckGo / Google / Яндекс).",
            parameters = schema(
                mapOf(
                    "query" to str("Поисковый запрос"),
                    "engine" to str("Поисковик: duckduckgo, google или yandex"),
                    "max_results" to int("Максимум результатов", 8)
                ),
                required = listOf("query")
            ),
            required = listOf("query"),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply {
                put("query", "поисковый запрос"); put("engine", "duckduckgo"); put("max_results", 8)
            }
        ),
        ToolDefinition(
            name = "browser_open",
            description = "Открыть веб-страницу в браузере (рендерит JS и сразу возвращает текст и пронумерованные элементы [1..N]).",
            parameters = schema(
                mapOf(
                    "url" to str("URL страницы"),
                    "wait_ms" to int("Ждать загрузки страницы, мс", 1400)
                ),
                required = listOf("url")
            ),
            required = listOf("url"),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply {
                put("url", "https://example.com"); put("wait_ms", 1400)
            }
        ),
        ToolDefinition(
            name = "browser_read",
            description = "Перечитать текст и список интерактивных элементов [1..N] текущей открытой страницы.",
            parameters = schema(
                mapOf(
                    "max_chars" to int("Максимум символов текста", 8000),
                    "include_elements" to bool("Включать список элементов", true)
                ),
                required = emptyList()
            ),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply {
                put("max_chars", 8000); put("include_elements", true)
            }
        ),
        ToolDefinition(
            name = "browser_click",
            description = "Нажать на ссылку/кнопку по element_id (из browser_open/browser_read), CSS-селектору или тексту.",
            parameters = schema(
                mapOf(
                    "element_id" to int("ID элемента из [1..N]"),
                    "selector" to str("CSS-селектор элемента"),
                    "text" to str("Видимый текст элемента")
                ),
                required = emptyList()
            ),
            risk = ToolRisk.BROWSER,
            exampleArgs = JSONObject().apply { put("element_id", 5) }
        ),
        ToolDefinition(
            name = "browser_type",
            description = "Ввести текст в поле ввода и опционально нажать Enter.",
            parameters = schema(
                mapOf(
                    "element_id" to int("ID поля ввода"),
                    "selector" to str("CSS-селектор поля ввода"),
                    "text" to str("Текст для ввода"),
                    "press_enter" to bool("Нажать Enter после ввода", true),
                    "clear" to bool("Очистить поле перед вводом", true)
                ),
                required = listOf("text")
            ),
            required = listOf("text"),
            risk = ToolRisk.BROWSER,
            exampleArgs = JSONObject().apply {
                put("element_id", 2); put("text", "запрос"); put("press_enter", true); put("clear", true)
            }
        ),
        ToolDefinition(
            name = "browser_scroll",
            description = "Прокрутить страницу (\"down\", \"up\", \"top\", \"bottom\").",
            parameters = schema(
                mapOf(
                    "direction" to enumStr("Направление прокрутки", listOf("down", "up", "top", "bottom"), "down"),
                    "amount" to int("Смещение в пикселях", 700)
                ),
                required = emptyList()
            ),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply {
                put("direction", "down"); put("amount", 700)
            }
        ),
        ToolDefinition(
            name = "browser_back",
            description = "Навигация по истории браузера (\"back\", \"forward\", \"reload\").",
            parameters = schema(
                mapOf(
                    "action" to enumStr("Действие навигации", listOf("back", "forward", "reload"), "back")
                ),
                required = emptyList()
            ),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply { put("action", "back") }
        ),
        ToolDefinition(
            name = "browser_screenshot",
            description = "Снять скриншот открытой веб-страницы (Vision-модель увидит изображение; опционально сохранить в Download).",
            parameters = schema(
                mapOf(
                    "save_to_downloads" to bool("Сохранить скриншот в Download", false)
                ),
                required = emptyList()
            ),
            risk = ToolRisk.READ_ONLY,
            exampleArgs = JSONObject().apply { put("save_to_downloads", false) }
        ),
        ToolDefinition(
            name = "browser_eval_js",
            description = "Выполнить JavaScript в контексте текущей открытой страницы.",
            parameters = schema(
                mapOf(
                    "script" to str("JavaScript-код, результат возвращается как строка")
                ),
                required = listOf("script")
            ),
            required = listOf("script"),
            risk = ToolRisk.BROWSER,
            exampleArgs = JSONObject().apply { put("script", "return document.title;") }
        )
    )

    private val byName: Map<String, ToolDefinition> = all.associateBy { it.name }

    fun byName(name: String): ToolDefinition? = byName[name]

    fun filter(enabled: Set<String>): List<ToolDefinition> = all.filter { it.name in enabled }

    /** Риск инструмента; `mcp_call` — [ToolRisk.MCP], неизвестные — [ToolRisk.UNKNOWN]. */
    fun riskOf(name: String): ToolRisk = when (name) {
        "mcp_call" -> ToolRisk.MCP
        else -> byName[name]?.risk ?: ToolRisk.UNKNOWN
    }

    /** OpenAI-совместимый `tools` для запроса chat/completions. */
    fun toOpenAiTools(definitions: List<ToolDefinition> = all): JSONArray {
        val arr = JSONArray()
        for (def in definitions) {
            arr.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", def.name)
                    put("description", def.description)
                    put("parameters", def.parameters)
                })
            })
        }
        return arr
    }

    /**
     * Номерованный список инструментов для системного промпта текстового протокола,
     * сгенерированный из реестра (группы: файлы/Termux и браузер).
     */
    fun promptSection(
        includeTodoWrite: Boolean = true,
        allowedTools: Set<String>? = null
    ): String {
        var source = if (includeTodoWrite) all else all.filter { it.name != "todo_write" }
        val allowed = allowedTools
        if (allowed != null) source = source.filter { it.name in allowed }
        val fileTools = source.filter { !it.name.startsWith("browser_") }
        val browserTools = source.filter { it.name.startsWith("browser_") }
        fun render(tools: List<ToolDefinition>, startIndex: Int): String = buildString {
            tools.forEachIndexed { i, def ->
                append("${startIndex + i}. ${def.name} — ${def.description}\n")
                append("   args: ${def.exampleArgs.toString()}\n")
            }
        }
        return buildString {
            append("Доступные инструменты (файлы и Termux):\n")
            append(render(fileTools, 1))
            append("\nДоступные инструменты (встроенный интерактивный браузер):\n")
            append(render(browserTools, fileTools.size + 1))
        }.trimEnd()
    }

    private fun str(description: String): JSONObject = JSONObject().apply {
        put("type", "string")
        put("description", description)
    }

    private fun int(description: String, default: Int? = null): JSONObject = JSONObject().apply {
        put("type", "integer")
        put("description", description)
        if (default != null) put("default", default)
    }

    private fun bool(description: String, default: Boolean): JSONObject = JSONObject().apply {
        put("type", "boolean")
        put("description", description)
        put("default", default)
    }

    private fun enumStr(description: String, values: List<String>, default: String): JSONObject =
        JSONObject().apply {
            put("type", "string")
            put("description", description)
            put("enum", JSONArray(values))
            put("default", default)
        }

    private fun schema(properties: Map<String, JSONObject>, required: List<String>): JSONObject =
        JSONObject().apply {
            put("type", "object")
            val props = JSONObject()
            for ((name, prop) in properties) props.put(name, prop)
            put("properties", props)
            if (required.isNotEmpty()) put("required", JSONArray(required))
            put("additionalProperties", false)
        }
}

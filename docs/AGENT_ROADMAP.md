# План развития агента

Документ фиксирует план рефакторинга: превратить приложение из чата с инструментами
в полноценный агент в духе OpenCode.

**Статус:** Этап 2 выполнен в ветке `arena/4a55fab9-llm` (CI зелёный: подписанный
release APK собран, run 51687710219); следующий — Этап 3 (состояние сессии и todo).

## 1. Главный вывод

Менять нужно не инструменты (их уже 21 и они хороши), а три слоя:

1. **оркестрация** — сейчас живёт внутри `LLMViewModel.sendMessage`;
2. **протокол вызова инструментов** — сейчас это текст XML в системном промпте;
3. **состояние сессии** — сейчас это плоский список сообщений в SQLite.

Всё остальное (контекст, права, наблюдаемость, UI) — следствие. Локальные GGUF-модели
выносим за фичефлаг и считаем просто ещё одним `ModelClient`.

## 2. Корневые причины (почему это ещё не агент)

| № | Проблема | Где | Чем плохо |
|---|---|---|---|
| 1 | Оркестрация внутри ViewModel | `LLMViewModel.sendMessage` (цикл `for step in 1..20`) | не тестируется, не переиспользуется, любой чих ломает UI |
| 2 | Цикл продублирован | облачный и локальный контуры | два поведения, баги правятся дважды |
| 3 | Протокол инструментов — текст XML в промпте | `AgentTools.buildAgentSystemPrompt` + парсер | модель путает теги, аргументы не валидируются, нет типов и ретрая |
| 4 | Нет состояния сессии | `ChatDatabaseHelper` = плоский список сообщений | нет плана и шагов, задачу нельзя продолжить после обрыва |
| 5 | Нет бюджета контекста | в промпт идут история, скиллы и телеметрия целиком | длинная задача → переполнение и деградация |
| 6 | Нет политики прав | write/delete/termux выполняются сразу | один неудачный шаг модели — потерянные файлы |
| 7 | Нет наблюдаемости | — | непонятно, где именно модель сломалась |
| 8 | UI-монолит | `ui/ChatScreen.kt` (~2983 строки) | каждая правка интерфейса — чтение тысяч строк |
| 9 | Нет стоп-условий | цикл | модель может 20 раз долбить один инструмент |

## 3. Целевая архитектура

```
ui/            тонкие экраны: рендер + интенты, никакой логики
agent/
  AgentEngine.kt      единый цикл: Plan -> Act -> Observe
  AgentSession.kt     состояние: сообщения, todo, шаги, usage
  ContextBuilder.kt   сборка промпта + бюджет токенов
  Compactor.kt        суммаризация старой истории
  ToolRegistry.kt     реестр инструментов (имя, схема, риск)
  AgentTrace.kt       пошаговый лог
llm/
  ModelClient.kt      interface { stream(messages, tools) }
  OpenAiCompatibleClient / DeepSeekWebClient / LocalLlamaClient

tools/
  FileTools / TermuxTools / BrowserTools / DeviceTools / McpTools / SkillTool
security/
  PermissionGate.kt   классы риска + подтверждения
```

## 4. Этапы

**Этап 0 — вынести цикл, не меняя поведения.** Вытащить оркестрацию из `LLMViewModel`
в `agent/AgentEngine.kt` и `agent/AgentSession.kt`, убрать дублирование облачного и
локального контуров.

_Критерий: APK собирается в CI, чат работает как раньше._

**Этап 1 — единый `ModelClient`.** Убить ветвление облако/локо внутри логики шагов;
локальный llama.cpp — отдельный клиент за фичефлагом.

**Этап 2 — нормальный tool calling.** Для OpenAI-совместимых провайдеров — нативные
`tools` с JSON Schema и парсинг `tool_calls`; для `DEEPSEEK_WEB` — строгий текстовый
протокол через `kotlinx.serialization` и один ретрай при ошибке парсинга.

**Этап 3 — состояние сессии и todo.** Таблица `todo`, инструмент `todo_write`,
текущий список задач в системном промпте.

**Этап 4 — бюджет контекста и компакция.** Эвристика `chars/4` (или токенизатор GGUF),
при >70 % бюджета старая история сжимается в summary. Результат инструмента обрезается
(~8k символов) с пометкой «обрезано, дочитай через read_file offset».

**Этап 5 — права.** Диалог подтверждения по классу риска, «разрешить для сессии/папки»,
чёрный список команд Termux (`rm -rf /`, `dd`, `mkfs`, `format`) — всегда через confirm.

**Этап 6 — устойчивость цикла.** Стоп-условия: max steps, max tokens, одинаковый вызов 3 раза подряд; таймауты на инструмент; ошибка инструмента уходит модели как наблюдение.

**Этап 7 — UI.** Разбить `ChatScreen.kt` по файлам: `ChatList`, `MessageBubble`,
`InputBar`, `ToolCallCard`, `TodoSheet`, `PermissionDialog`, `TraceSheet`.

**Этап 8 — наблюдаемость.** Панель «Трейс»: шаг, инструмент, аргументы, время, токены, результат.

**Этап 9 — режимы plan/build и субагенты.** MCP и скиллы ложатся сюда без переделок.

## 5. Риски

- один этап = один коммит в рабочую ветку + зелёный workflow. Никаких «пять этапов одним коммитом».
- **Нативные tools зависят от провайдера**: если OpenAI-совместимый шлюз не отдаёт `tool_calls`, текстовый протокол остаётся резервным путём и должен работать не хуже.

## 6. Журнал выполнения

### Этап 0 — вынести цикл, не меняя поведения (ветка `arena/4a55fab9-llm`)

- Новый `agent/AgentEngine.kt`: единый цикл Plan -> Act -> Observe. Различия
  контуров сведены к `AgentStepSource` и `AgentEngineConfig` (нативные
  `tool_calls`, продолжение по `length`, итоговый шаг на лимите шагов,
  обрезка наблюдения до 4000 символов, формулировки восстановления и статусы).
- `agent/OpenAiStepSource.kt` — тонкая обёртка над `OpenCodeClient.streamChatCompletions`;
  `agent/LocalStepSource.kt` — над `LlamaBridge` (сохранено отсечение по
  `STOP_MARKERS`). Оба контура теперь ходят по одной истории `List<ApiChatMessage>`.
- `agent/AgentSession.kt` дополнен историей, счётчиком токенов и `stepsPrefix()`;
  вызовы/результаты инструментов тоже фиксируются в сессии.
- `LLMViewModel.sendMessage`: удалены обе ветки цикла (~490 строк) и дубли финала;
  остался один `AgentEngine.run` + общая финальная обработка. UI не трогался.
  `executeAgentToolCalls` остался в ViewModel за контрактом `AgentToolExecutor`
  (подтверждения — это UI-состояние).
- Намеренное единственное изменение: локальный контур теперь тоже попадает в
  `try/catch` финальной обработки (раньше исключение из нативной генерации
  убивало job без сброса `isGenerating`).
- Проверка: локально нет JDK/Android SDK (хосты SDK вне разрешённых), поэтому
  компиляция — только CI; `build-signed` (workflow_dispatch на ветке) зелёный,
  подписанный release APK собран. Статически
  проверены баланс скобок и отсутствие ссылок на удалённые `rolesList` /
  `contentsList` / `buildStepsPrefix`. Движок теперь тестируем, но тестовой
  инфраструктуры в проекте нет — тесты появятся вместе с Этапом 1.


### Этап 1 — единый `ModelClient` (ветка `arena/4a55fab9-llm`)

- Новый пакет `llm/`: `ModelClient` (`stream(messages, onToken, isCancelled)`),
  `ModelCapabilities` и `RecoveryPrompts` (тексты восстановления облака/локального
  контура сохранены как два набора). `AgentEngine` ходит напрямую в клиент;
  промежуточный `AgentStepSource` и `OpenAiStepSource`/`LocalStepSource` удалены.
- `OpenAiCompatibleClient` — обёртка над `OpenCodeClient.streamChatCompletions`
  для всех API-провайдеров (включая нативный Anthropic внутри `OpenCodeClient`).
- `LocalLlamaClient` — обёртка над `LlamaBridge` (отсечение по `STOP_MARKERS`
  сохранено) за фичефлагом `LLMFlags.LOCAL_GGUF_ENABLED = false`. Фабрика
  `ModelClientFactory` — единственная точка, где провайдер превращается в клиент;
  она же отдаёт `ModelReadiness` вместо трёх разрозненных проверок в `sendMessage`.
- В `LLMViewModel.sendMessage` ветвления по `LOCAL_GGUF` внутри логики шагов
  не осталось: история, компактность скиллов, конфиг движка и финал берутся из
  `modelClient.capabilities`. Ключ читается безусловно (`SecureKeyStore.getKey`
  для `LOCAL_GGUF` уже возвращает `""`).
- `DeepSeekWebClient` сознательно не создан: веб-чат — не messages-транспорт
  (скрейп WebView + свой `DeepSeekWebController.runToolLoop`), фабрика на него
  бросает `IllegalStateException`, путь через `startHiddenWebExchange` не тронут.


### Этап 2 — нормальный tool calling (ветка `arena/4a55fab9-llm`)

- `agent/ToolRegistry.kt`: все 20 инструментов описывают себя — имя, описание,
  JSON Schema параметров, класс риска (`ToolRisk`). Список в системном промпте
  генерируется из реестра (`buildAgentSystemPrompt` больше не хранит дубль),
  `needsConfirmation` берёт read-only классификацию из реестра.
- `ModelClient.stream` получил параметр `tools`. `OpenCodeClient` теперь
  отправляет `tools` + `tool_choice: "auto"` (парсинг `tool_calls` уже был),
  пробрасывает их через Vision/Thinking fallback и откатывается без `tools`
  при 400 про tools — текстовый `<tool_call>` остаётся резервным путём.
  Нативные `tool_calls` в движке теперь авторитетны (текст — fallback).
  Anthropic Messages API пока без нативных tools (нет парсинга `tool_use`
  и `tool_result` history): `supportsNativeToolCalls = false` для него.
- `DEEPSEEK_WEB`: новый `agent/TextToolProtocol.kt` на kotlinx.serialization —
  строгий парсинг `<tool_call>` (валидный JSON `{"tool", "args"}`, имя только
  из разрешённых). `DeepSeekWebController.runToolLoop` делает один ретрай с
  сообщением-исправлением при ошибке парсинга, затем как раньше отдаёт текст.
- Добавлены плагин и зависимость `kotlinx-serialization-json:1.7.3`.

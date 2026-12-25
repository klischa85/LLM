# План и журнал развития агента

Документ описывает текущую архитектуру приложения и сохраняет исторический журнал
рефакторинга чата с инструментами в полноценного агента.

**Текущее состояние:** этапы 0–10 выполнены. Релизы `v2.0.0` и `v2.1.0`
(`versionCode = 51`) опубликованы. `v2.1.0` добавляет контекстно-зависимый
лимит шагов агента. Signed CI для релизного коммита `b9d605c` — run
`51767585559`, job `160037104709`; итоговый release-tag run — `51768192392`,
job `160039050891`. Опубликованный APK имеет SHA-256
`79b6cfc6ad24984b8efa641982b493e260cd3230bf9595b981c290eba6d1f195`.
Device runtime test не выполнялся.

## 1. Текущая архитектура

- `agent/AgentEngine.kt` — единый цикл Plan → Act → Observe; `LLMViewModel`
  отвечает за UI, подтверждения и интеграцию инструментов.
- `agent/AgentSession.kt` и SQLite — состояние сессии, история, todo и шаги.
- `llm/ModelClient.kt` + `ModelClientFactory.kt` — единый транспорт для облачных
  и локальных клиентов; `DeepSeekWebClient` намеренно не создан, поскольку
  веб-чат использует отдельный WebView loop.
- `ToolRegistry.kt`, native `tool_calls` и `TextToolProtocol.kt` — описания
  инструментов, JSON Schema и текстовый fallback.
- `ContextBuilder.kt`, `Compactor.kt` и `AgentStepLimit.kt` — бюджет контекста,
  компакция и лимит шагов на основе метаданных провайдера.
- `PermissionGate.kt`, PLAN/BUILD и `SubagentRunner.kt` — права, подтверждения
  и изолированные read-only subagent-сессии.
- `ui/ChatScreen.kt` разбит на focused-компоненты; `TraceSheet` и `TodoSheet`
  показывают шаги агента и персистентные задачи.

## 2. Исторические корневые причины (до рефакторинга)

Таблица ниже сохранена как контекст исходного состояния. Она не описывает
текущий код: orchestration, session state, context budget, права, trace и UI
уже вынесены в отдельные компоненты.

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

## 3. Текущая архитектура

```
ui/                 ChatScreen + focused Compose-компоненты
agent/
  AgentEngine.kt    единый цикл: Plan -> Act -> Observe
  AgentSession.kt   сообщения, todo, шаги и usage
  AgentModes.kt     PLAN / BUILD
  ContextBuilder.kt оценка контекста и бюджет токенов
  Compactor.kt      суммаризация старой истории
  AgentStepLimit.kt контекстно-зависимый лимит шагов
  ToolRegistry.kt   имена, JSON Schema и классы риска инструментов
  TextToolProtocol.kt строгий текстовый protocol для WebView
  SubagentRunner.kt изолированный read-only subagent
llm/
  ModelClient.kt    общий transport interface
  ModelClientFactory.kt выбор client и readiness
  OpenAiCompatibleClient.kt облачные OpenAI-совместимые провайдеры
  LocalLlamaClient.kt локальный GGUF за feature flag
api/
  OpenCodeClient.kt HTTP /models, streaming и provider metadata
security/
  PermissionGate.kt классы риска и подтверждения
```

## 4. Этапы

Этапы 0–10 выполнены; формулировки ниже сохранены как исходный план.
**Этап 10 — контекстно-зависимый лимит шагов** выполнен после релиза `v2.0.0`
и включён в опубликованный релиз `v2.1.0`.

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

**Этап 10 — контекстно-зависимый лимит шагов.** Провайдер `/models` передаёт
контекст выбранной модели; `AgentStepLimit` рассчитывает доступный бюджет после
резерва под ответ и ограничивает основной агентный цикл диапазоном 3–20 шагов.
Отдельные лимиты subagent и DeepSeek WebView не меняются.

## 5. Риски и ограничения

- **Метаданные контекста зависят от провайдера.** Если `/models` не возвращает
  контекст, используется conservative fallback `32768/8192`; каталог можно
  обновить кнопкой обновления моделей.
- **Нативные tools зависят от провайдера**: если OpenAI-совместимый шлюз не
  отдаёт `tool_calls`, текстовый протокол остаётся резервным путём.
- Signed CI подтверждает компиляцию, сборку APK и подпись, но не заменяет
  device runtime test. План/Build, права и subagent isolation требуют отдельной
  проверки на устройстве.
- Process rule для дальнейших этапов: один этап = один коммит в рабочую ветку
  и зелёный workflow.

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
- Добавлены плагин и зависимость `kotlinx-serialization-json:1.6.3` (совместима с Kotlin 1.9.24).


### Этап 3 — состояние сессии и todo (ветка `arena/4a55fab9-llm`)

- `ChatDatabaseHelper` переведён на версию 2: добавлена таблица `todo` с
  составным ключом `(chat_id, id)`, индексом и cascading delete. Миграция v1 → v2
  не удаляет чаты и сообщения. `getTodos`/`replaceTodos` читают и атомарно
  заменяют полный список задач отдельно для каждого чата.
- Новый `agent/TodoPrompt.kt` и модели `data/TodoItem.kt` (`TodoItem` и `TodoStatus`):
  статусы `pending`, `in_progress`, `done`; системный блок с маркерами позволяет
  `AgentSession.setTodos` заменять список в системном промпте перед следующим
  шагом модели.
- `ToolRegistry` дополнен `todo_write`: JSON Schema принимает полный массив
  `todos` с `title`, необязательными `id` и `status`. `AgentTools` валидирует
  список целиком (включая уникальность ID и известные статусы), затем сохраняет
  его в БД. В обычном режиме обновление служебного todo не требует подтверждения;
  `CONFIRM_ALL` по-прежнему спрашивает.
- `LLMViewModel` загружает начальные задачи из БД, передаёт `chatId` в
  `AgentTools.execute`, а после успешного `todo_write` обновляет рабочий снимок
  `AgentSession`. Таким образом следующий модельный шаг видит актуальный план.
- Веб-tool-loop `DEEPSEEK_WEB` в этом этапе не получает `todo_write`: у его
  контроллера нет контекста `chatId`; его системный префикс явно исключает этот
  инструмент, чтобы не обещать недоступную операцию. Нативный цикл и текстовый
  fallback для локальных/Anthropic моделей поддерживают todo.
- Проверка: `build-signed` (workflow_dispatch) зелёный, run `51720773860`,
  подписанный release APK собран. Локальной Android toolchain в песочнице нет.


### Этап 4 — бюджет контекста и компакция (ветка `arena/4a55fab9-llm`)

- Новый `agent/ContextBuilder.kt`: оценка истории эвристикой `chars/4` с overhead
  сообщений и учётом data URL изображений. Компакция срабатывает при занятости
  более 70% доступного под промпт бюджета. В `ModelCapabilities` добавлены
  `contextWindowTokens`/`reservedOutputTokens`: облачный общий бюджет 32768/8192,
  локальный GGUF 4096/2048 (контекст, созданный `nativeLoadModel`).
- Новый `agent/Compactor.kt`: старая история суммаризируется через тот же
  `ModelClient` без инструментов. Системный промпт и текущее user/observation
  сохраняются; предыдущая сводка заменяется, а не накапливается. Transcript и
  summary ограничены по бюджету, при ошибке модели используется детерминированный
  fallback, отмена не заменяет историю частичной сводкой.
- `AgentEngine` проверяет бюджет перед каждым модельным обращением, включая
  итоговый summary на лимите шагов. `AgentSession.replaceHistory` применяет
  результат компакции, сохраняя todo, шаги и счётчики.
- Результаты инструментов обрезаются по каждому `<tool_result>` с сохранением
  тегов и пометкой «обрезано, дочитай через read_file offset»: облачный лимит
  8000 символов, локальный прежний строгий лимит 4000. Веб-tool-loop сохраняет
  свой лимит 6000, но теперь тоже добавляет пометку об обрезке.
- Компакция включается только в агентном цикле; обычный чат не получает лишних
  summary-запросов. Проверка: `build-signed` зелёный, run `51722087921`, signed
  release APK собран. Локальной Android toolchain в песочнице нет.


### Этап 5 — права и подтверждения (ветка `arena/4a55fab9-llm`)

- Новый `security/PermissionGate.kt` хранит grants только в памяти ViewModel и
  разделяет их по `chatId`. Session grant привязан к tool и SHA-256 JSON аргументов
  (точно такой же вызов), folder grant — к tool и канонической родительской папке.
  Grant очищаются при удалении чата и при закрытии ViewModel.
- `AgentTools.needsConfirmation` теперь явно использует `ToolRisk`: опасные классы
  требуют подтверждения, а прежние исключения для новых файлов, `mkdir`, todo и
  чувствительных браузерных действий сохранены. Blacklist Termux проверяется до
  режима AUTO и MCP-политики: `rm -rf` с корневой целью, `dd`, `mkfs*` и `format`
  всегда требуют подтверждения, в том числе повторно после одного разрешения.
- Grant доступны только неопасным обратимым `write_file`/`edit_file`/`move_file`/
  `mkdir` и не чувствительным `browser_click`/`browser_type`. Удаление, Termux,
  JS, Enter, перезапись существующего `write_file`/destination `move_file`,
  защищённые и некорректные пути broad grants не получают. Folder grant не
  выдаётся для корня хранилища или между разными папками.
- `LLMViewModel` различает «один раз», «тот же вызов · сессия», «в папке» и
  «отклонить»; решение передаётся через `CompletableDeferred`, а cancellation и
  denial путь сохраняются. `ToolApprovalCard` показывает класс риска и доступные
  варианты разрешения. Отдельный WebView tool-loop его политики не меняет.
- Проверка: статические assertions, `git diff --check`, баланс скобок и smoke-check
  blacklist; `build-signed` (workflow_dispatch) зелёный, run `51723733657`, signed
  release APK собран и сертификат проверен. Локальной Android toolchain в песочнице нет.


### Этап 6 — устойчивость цикла (ветка `arena/4a55fab9-llm`)

- В `AgentEngineConfig` добавлены общий лимит токенов запуска, порог одинаковых
  вызовов и таймаут инструмента. Существующий `maxSteps = 20` сохранён; cloud run
  budget — 8192 токена, local GGUF — 4096. Обычный чат вне агентного цикла лимит
  токенов не получает.
- Token budget accounting общий для основных шагов, итогового summary и компакции.
  `Compactor.compact` получил `acceptToken`, поэтому принятые куски учитываются один
  раз, а остановка по лимиту не помечается как отмена пользователем. `AgentRunResult`
  содержит `stopReason` (`STEP_LIMIT`, `TOKEN_LIMIT`, `REPEATED_CALL`) и UI показывает
  причину; при пустом ответе добавляется понятный fallback.
- Repeat guard останавливает запуск до выполнения batch, если одинаковый вызов
  (`tool` + JSON аргументов) повторяется третье раз подряд. Таким образом третий
  side effect невозможен; разные вызовы и recovery-шаги не считаются consecutive.
- Таймаут фактического выполнения инструмента реализован и в engine, и в
  `ViewModel` для каждого вызова. Интерактивное ожидание approval не входит в
  таймаут; собственный `timeout_sec` Termux сохраняется с небольшим запасом guard.
  Timeout и не-cancellation исключения становятся `AgentToolResult(ok=false)` и
  попадают в observation/step log, а модель может скорректировать следующий шаг.
- `AgentTools.execute` не проглатывает `CancellationException`; `activeToolStatus`
  сбрасывается в `finally`. Local GGUF дополнительно вызывает `stopGeneration()`
  при cancellation, чтобы native generate действительно останавливалась. Отдельный
  WebView tool-loop и его политика не изменены.
- Проверка: статические assertions, `git diff --check` и баланс скобок; `build-signed`
  (workflow_dispatch) зелёный, run `51726171248`, signed release APK собран и
  сертификат проверен. Локальной Android toolchain в песочнице нет.


### Этап 7 — UI (структурный перенос, без изменения поведения)

- `ChatScreen.kt` разбит на focused-файлы: `ChatList.kt` (список сообщений,
  auto-scroll и пустое состояние), `MessageBubble.kt` (сообщение и rollback),
  `InputBar.kt` (quick prompts, очередь и поле ввода), `ToolCallCard.kt`
  (approval и активный статус инструмента), `PermissionDialog.kt`,
  `ProviderSettingsDialog.kt`, `ChatControls.kt` и `TraceSheet.kt`.
- Сигнатуры существующих composables и callbacks сохранены; тела перенесены
  без изменения логики. `ChatScreen` остался orchestration(screen) и теперь
  содержит около 480 строк вместо примерно 3000. `TraceSheet.kt` содержит
  существующий agent-steps UI; новая observability-панель Этапа 8 не добавлена.
- В исходном `ChatScreen.kt` и `ui/` не было `TodoSheet`. Поскольку этот этап
  выполняется как перенос без новой функциональности, новый todo-интерфейс не
  выдумывался: персистентное состояние задач остаётся реализованным в Этапе 3.
- Проверка: `git diff --check`, баланс скобок и проверка всех 15 исходных
  composables; `build-signed` (workflow_dispatch) зелёный, run `51727176992`,
  signed release APK собран и сертификат проверен. Device runtime test не
  выполнялся; локальной Android toolchain в песочнице нет.


### Этап 8 — наблюдаемость (ветка `arena/4a55fab9-llm`)

- `AgentStepLog` дополнен опциональными `modelStep` и `tokens`: номер шага
  агентного цикла и количество принятых токенов модельного шага, породившего
  вызов инструмента. Поля сериализуются внутри существующего `<agent_steps_json>`;
  старые сообщения без них читаются с `modelStep = 0` и `tokens = null`, миграция
  БД не требуется.
- `AgentEngine` фиксирует дельту accepted tokens для каждого модельного шага и
  передаёт её в `AgentToolExecutor`. Токены компакции не приписываются к шагу
  инструментов; повторный accounting не добавляется.
- `LLMViewModel` сохраняет метрики и для выполненных, и для отклонённых
  инструментов. Существующие `durationMs`, `argsPreview` и `output` остаются
  источниками времени, аргументов и результата; ошибки и таймауты по-прежнему
  попадают в трейс как `error`.
- `TraceSheet` теперь называется «Трейс агента» и показывает номер шага,
  инструмент, токены модели, время и раскрывающиеся аргументы/результат.
- Проверка: `git diff --check`, баланс скобок и signed `build-signed`
  (workflow_dispatch) зелёный, run `51729362192`, job `159914529399`; signed
  release APK собран и сертификат проверен. Device runtime test не выполнялся;
  локальной Android toolchain в песочнице нет.


### Этап 9 — режимы plan/build и субагенты (follow-up `aea7f26`)

- `AgentExecutionMode` стал единым источником режима в `UiState`,
  `AgentEngineConfig` и проводке запуска. Режим сохраняется в `execution_mode`;
  прежний `plan_only_mode` используется только как миграционный fallback.
  Quick Controls переключает Plan/Build, а PLAN явно описывается как режим без
  инструментов, а не как read-only tool session.
- `AgentEngine` центрально запрещает native и текстовые вызовы в PLAN. В PLAN не
  добавляются BUILD agent prompt, MCP prompt и native tool definitions; пустой
  ответ восстанавливается план-only подсказкой без инструкций вызова инструментов.
  Отдельный allowlist применяется и к native, и к extracted calls. Запрещённые
  вызовы не передаются executor, а фиксируются в trace со статусом `denied`.
- `delegate_task` запускает специализированного subagent с обязательным
  подтверждением родителя. Subagent получает только `list_dir`, `read_file`,
  `search_files`, `file_info` и MCP с `readOnlyHint=true`; запись, todo, браузер,
  Termux, nested delegation и неизвестные инструменты запрещены. Textual protocol
  и read-only MCP prompt явно описаны; parent chatId не передаётся в
  isolated executor, поэтому todo родителя нельзя изменить даже при bypass policy.
- Сохранены лимиты subagent: 3 model steps, 60 секунд на run и 15 секунд на
  инструмент. Stage 8 trace сохраняет modelStep/tokens и denial observations;
  Stage 7/8 TodoSheet и персистентный snapshot todo не изменены.
- Отдельный DeepSeek WebView loop также honors PLAN: hidden exchange не запускает
  tool loop, full-screen UI скрывает execution path, а `ToolPolicy` возвращает
  plan-only ответ до parse/retry/execute. BUILD web behavior остаётся прежним.
- Проверка: `git diff --check`, delimiter checks и static policy assertions;
  signed `build-signed` (workflow_dispatch) зелёный, run `51747775737`, job
  `159973408539` (3m41s), APK certificate и artifact steps успешно. Device
  runtime test не выполнялся; локальной Android toolchain в песочнице нет.


### Этап 10 — контекстно-зависимый лимит шагов (`587212a`, `c216cba`)

- `OpenCodeClient` сохраняет context metadata из `/models` (включая
  `context_length`, `context_window` и `limit.context`) и загружает каталог
  в фоновом потоке перед агентным запуском.
- `OpenAiCompatibleClient` передаёт контекст и reserved output в capabilities;
  `AgentStepLimit` использует доступный бюджет с шагом 1024 токена и clamp 3–20.
  При отсутствии метаданных применяется fallback `32768/8192`.
- `LLMViewModel` передаёт динамический `maxSteps` в `AgentEngineConfig`;
  обычный чат по-прежнему получает один шаг. Лимиты subagent и DeepSeek WebView
  не изменены.
- Проверка: `git diff --check`; signed CI для `c216cba` — run `51761669839`,
  job `160018104228`; итоговый release-tag run `v2.1.0` — `51768192392`,
  job `160039050891`. Device runtime test не выполнялся.

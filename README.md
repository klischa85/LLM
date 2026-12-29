# LLM Notes — облачный LLM-ассистент для Android

Русскоязычный персональный ассистент для Android (Infinix Note 30, Helio G99, 8 ГБ ОЗУ) с
**облачными** провайдерами LLM. Локальный инференс GGUF/llama.cpp полностью удалён из
приложения: APK не содержит весов моделей и не выполняет генерацию на устройстве.

Лицензия: **Apache 2.0** (tinyasr — GPL-3.0-or-later, см. раздел «Голосовой ввод»).

---

## Возможности

- **Облачные провайдеры** (`api/OpenCodeClient.kt`): Google Gemini, OpenRouter, Groq,
  Cerebras, SambaNova, GitHub Models, HuggingFace, Mistral, NVIDIA NIM, Cohere, DeepSeek API,
  OpenAI, Anthropic (нативный Messages API), xAI, OpenCode ZEN/GO, DeepSeek Web (вход в
  веб-чат без API-ключа) и свой OpenAI-совместимый HTTPS-сервер (HTTP — только localhost/127.0.0.1).
- **Агентный режим**: файловые инструменты в общем внешнем хранилище, встроенный браузер,
  Termux `RUN_COMMAND`, MCP-серверы, скиллы `SKILL.md`, PLAN/BUILD-режимы.
- **Безопасность**: подтверждение опасных действий (`PermissionGate` + `AgentConfirmationMode`),
  единая проверка подтверждения для нативного агента и веб-tool-loop DeepSeek; API-ключи и
  MCP-токены шифруются только через Android Keystore (без предсказуемого fallback-ключа);
  cleartext разрешён только для loopback; браузер и загрузчики блокируют localhost/частные сети
  и приватные каталоги приложений.
- **Чтение файлов**: вложения любых форматов (изображения, PDF, DOCX/XLSX/PPTX, EPUB/FB2/RTF,
  архивы, аудио/видео, текст), меню «Поделиться» Android, буфер обмена.
- **DeepSeek Web**: скрытый WebView для чата без API-ключа; tool-loop использует те же
  подтверждения и разрешения, что и нативный агент.
- **История чатов**: SQLite, несколько сессий, очередь дополнений, откат сообщений.
- **Голосовой ввод**: локальное распознавание речи tinyasr (Rust/C API).
- **Виджет и быстрое окно запроса** (`QuickPromptActivity`).

---

## Структура репозитория

```
.github/workflows/
  ci.yml               # JVM-тесты, lint, detekt, структурные guard'ы и native smoke
  build-release.yml    # подписанный release APK по тегу + GitHub Release
  build-signed.yml     # подписанная сборка ветки
  build-voice.yml      # debug-сборка с tinyasr
android/
  app/
    build.gradle.kts
    src/main/
      AndroidManifest.xml
      cpp/             # JNI-мост tinyasr (CMake) + заглушки
      res/xml/network_security_config.xml
      java/com/klischa/llmnotes/
        agent/         # AgentEngine, сессии, контекст, инструменты, субагенты
        api/           # OpenCodeClient и протоколы провайдеров
        browser/       # встроенный WebView-браузер агента
        data/          # SQLite (чаты, todo)
        llm/           # ModelClient и OpenAI-совместимый клиент
        security/      # PermissionGate, SecureKeyStore, NetworkPolicy
        ui/            # Compose-интерфейс
        web/           # DeepSeek Web controller/bridge
    src/test/          # JVM-тесты (JUnit), C++ smoke-заголовки
  config/detekt/       # конфигурация detekt
scripts/
  build_tinyasr.sh     # сборка libtinyasr.a из закреплённого коммита
  ci/                  # run_native_tests.sh, check_guards.py, test_check_guards.py
training/              # опциональные скрипты подготовки данных/обучения (не входят в APK)
notebooks/             # Colab-ноутбук обучения (trust_remote_code отключён)
```

---

## Сборка

Требования: JDK 17+, Android SDK (platform 34, build-tools 34.0.0, NDK 26.1.10909125,
CMake 3.22.1), Gradle 8.6+. Для release-сборки обязательны переменные окружения
`ANDROID_KEYSTORE_FILE`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`,
`ANDROID_KEY_PASSWORD`.

```bash
cd android
gradle :app:assembleDebug --no-daemon
gradle :app:testDebugUnitTest :app:detekt :app:lintDebug --no-daemon
```

Проверки без Gradle:

```bash
python scripts/ci/test_check_guards.py
python scripts/ci/check_guards.py
bash scripts/ci/run_native_tests.sh
```

---

## Безопасность и конфигурация

- **API-ключи и MCP-токены** шифруются AES-256-GCM ключом Android Keystore. При недоступности
  Keystore приложение не сохраняет секреты (fail closed) и не использует слабый fallback-ключ.
  Старые значения формата `fb1:` больше не расшифровываются — ключ нужно ввести заново.
- **Custom OpenAI Base URL**: только `https://`; `http://` разрешён только для `localhost` и
  `127.0.0.1` (исключение в `network_security_config.xml`). Глобальный cleartext отключён.
- **MCP endpoint**: только HTTPS или точный loopback HTTP; редиректы не выполняются, чтобы
  Bearer-токен не ушёл на другой хост.
- **Инструменты агента**: destructive/командные инструменты требуют подтверждения согласно
  выбранному режиму. Для `run_termux` в AUTO без подтверждения разрешены только простые
  read-only команды из allowlist; все остальные (rm, find -delete, sh -c, python, пайпы,
  подстановки, `${IFS}`, обратные слеши и т.п.) всегда требуют подтверждения.
- **Браузер и загрузчики**: блокируются `localhost`, `*.local`, loopback/private/link-local/CGNAT/
  multicast/ULA IPv4/IPv6 (включая DNS-проверку и перехват подзапросов WebView). Загрузка
  скиллов — только HTTPS на публичный хост с ручной проверкой редиректов.
- **Файлы по пути в промпте**: `FileStorageManager` читает только общее внешнее хранилище
  (`/sdcard/...`, `Download/...`, `Documents/...`), исключая `/data`, `/proc`, `/system` и
  `Android/data|obb|media`. Приватные БД и ключи приложения через путь в сообщении не читаются.
- **Разрешения агента** отзываются при очистке чата, откате истории, удалении чата и закрытии
  ViewModel.
- **DeepSeek Web**: allowlist домены проверяются как точные или поддомены с ведущей точкой;
  неизвестные схемы и URL без host блокируются (fail closed). Диагностика пишется в logcat,
  без файлов в публичном `Download` и без URL. Очистка cookies браузера агента сохраняет
  cookies DeepSeek Web.

---

## Голосовой ввод (tinyasr, GPL-3.0)

Распознавание речи выполняется на устройстве через tinyasr (Rust, C API, модели INT4 ~33 МБ).
Кнопка микрофона запускает запись (16 кГц, моно) и потоковое распознавание (код `ru`, модель
`en-ru-uk`). Нужно разрешение `RECORD_AUDIO`. Модели (`en-ru-uk.tzf`, `silero_vad.onnx`) и
`libtinyasr.a` собираются в CI из закреплённого коммита и в репозиторий не коммитятся.

**Лицензия.** tinyasr распространяется под GPL-3.0-or-later. Поскольку библиотека линкуется в
APK статически, приложение в целом распространяется под GPL-3.0 (см. `LICENSE`).

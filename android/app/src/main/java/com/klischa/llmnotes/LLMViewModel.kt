package com.klischa.llmnotes

import android.app.ActivityManager
import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.klischa.llmnotes.agent.AgentCompactionCheckpointStore
import com.klischa.llmnotes.agent.AgentEngine
import com.klischa.llmnotes.agent.AgentEngineConfig
import com.klischa.llmnotes.agent.AgentStepLimit
import com.klischa.llmnotes.agent.AgentEventSink
import com.klischa.llmnotes.agent.AgentExecutionMode
import com.klischa.llmnotes.agent.AgentSession
import com.klischa.llmnotes.agent.AgentStopReason
import com.klischa.llmnotes.agent.AgentToolBatchResult
import com.klischa.llmnotes.agent.AgentToolExecutor
import com.klischa.llmnotes.agent.Compactor
import com.klischa.llmnotes.agent.OpenCodeLimits
import com.klischa.llmnotes.agent.SubagentRunner
import com.klischa.llmnotes.api.ApiChatMessage
import com.klischa.llmnotes.api.LLMProviderType
import com.klischa.llmnotes.api.OpenCodeClient
import com.klischa.llmnotes.api.migrateProviderSelection
import com.klischa.llmnotes.api.providerChoices
import com.klischa.llmnotes.browser.AgentBrowserEngine
import com.klischa.llmnotes.data.TodoItem
import com.klischa.llmnotes.llm.ModelClient
import com.klischa.llmnotes.llm.ModelClientFactory
import com.klischa.llmnotes.llm.ModelReadiness
import com.klischa.llmnotes.llm.LLMFlags
import com.klischa.llmnotes.llm.LocalModelInfo
import com.klischa.llmnotes.llm.formatLocalBytes
import com.klischa.llmnotes.browser.BrowserSearchEngine
import com.klischa.llmnotes.ui.ThemeMode
import com.klischa.llmnotes.security.PermissionGate
import com.klischa.llmnotes.security.SecureKeyStore
import com.klischa.llmnotes.ui.buildDeepSeekSystemPrefix
import com.klischa.llmnotes.web.DeepSeekWebBridge
import com.klischa.llmnotes.web.DeepSeekWebController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class MessageRole {
    USER,
    ASSISTANT
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: MessageRole,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val tokensPerSec: Float? = null,
    val isStreaming: Boolean = false
)

enum class SystemPromptPreset(val title: String, val prompt: String) {
    UNIVERSAL(
        "Универсальный",
        "Ты — умный, точный и лаконичный русскоязычный персональный ассистент. " +
        "Всегда отвечай исключительно на русском языке понятно и по существу."
    ),
    CONCISE(
        "Кратко",
        "Ты — лаконичный русскоязычный ассистент. Отвечай только на русском языке, предельно кратко и строго по делу."
    ),
    TASKS(
        "Задачи",
        "Ты — менеджер задач. Всегда отвечай на русском языке. Формируй структурированный список конкретных действий с чекбоксами [ ]."
    ),
    DIALOG(
        "Диалог",
        "Ты — дружелюбный и внимательный русскоязычный собеседник. Отвечай на русском языке, развернуто и живым языком."
    )
}

data class AttachedDoc(
    val name: String,
    val sizeBytes: Long,
    val content: String,
    val path: String? = null,
    val mimeType: String = "application/octet-stream",
    val category: AttachmentCategory = AttachmentCategory.TEXT,
    val imageBase64: String? = null,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val summaryBadge: String = ""
)

data class QueuedFollowUp(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val attachedDoc: AttachedDoc? = null,
    val attachedDocs: List<AttachedDoc> = emptyList(),
    val createdAt: Long = System.currentTimeMillis()
)

data class UiState(
    val isModelLoaded: Boolean = false,
    val isLoadingModel: Boolean = false,
    val modelPath: String = "",
    val isGenerating: Boolean = false,
    val inputText: String = "",
    val attachedDoc: AttachedDoc? = null,
    /** Несколько прикреплённых файлов (основной список; attachedDoc — устаревшее одиночное поле). */
    val attachedDocs: List<AttachedDoc> = emptyList(),
    val messages: List<ChatMessage> = emptyList(),
    val currentChatId: String = "",
    val chatSessions: List<com.klischa.llmnotes.data.ChatSession> = emptyList(),
    val providerType: LLMProviderType = LLMProviderType.OPENROUTER,
    /** False means that no cloud provider has been selected; providerType is only a placeholder. */
    val providerSelected: Boolean = false,
    // Только замаскированные отпечатки сохранённых ключей (открытые ключи НИКОГДА не хранятся в UiState)
    val savedKeyMasks: Map<LLMProviderType, String> = emptyMap(),
    val customBaseUrl: String = "",
    val openCodeSelectedModel: String = OpenCodeClient.getDefaultModel(LLMProviderType.OPENROUTER),
    val openCodeAvailableModels: List<String> = OpenCodeClient.OPENROUTER_DEFAULT_MODELS,
    val isProviderDialogVisible: Boolean = false,
    val isFetchingModels: Boolean = false,
    // Переключатель режима размышления (Thinking / <think>)
    val thinkingEnabled: Boolean = true,
    // Скиллы (Agent Skills / SKILL.md)
    val skills: List<AgentSkill> = emptyList(),
    val isSkillsDialogVisible: Boolean = false,
    val remoteSkillsCatalog: List<RemoteSkillEntry> = SkillManager.CURATED_REMOTE_SKILLS,
    val isFetchingSkill: Boolean = false,
    val isFetchingSkillCatalog: Boolean = false,
    val skillStatusMessage: String = "",
    // Очередь дополнений во время генерации ответа (не перебивает текущий ответ)
    val queuedFollowUps: List<QueuedFollowUp> = emptyList(),
    /** Persistent todo snapshot for the currently selected chat. */
    val todos: List<TodoItem> = emptyList(),
    val isTodoSheetVisible: Boolean = false,
    val systemPrompt: String = SystemPromptPreset.UNIVERSAL.prompt,
    val isSystemPromptExpanded: Boolean = false,
    val statusMessage: String = "Выберите облачный провайдер",
    val tokensPerSecond: Float = 0.0f,
    val totalTokensGenerated: Int = 0,
    val generationTimeSeconds: Float = 0.0f,
    val allocatedRamMb: Long = 0,
    /** Metadata returned by the native preflight/loader for the active local model. */
    val localModelInfo: LocalModelInfo? = null,
    val localModelErrorCode: String = "",
    val threadCount: Int = 2, // Оптимум 2 ядра Cortex-A76 для Helio G99
    val temperature: Float = 0.6f,
    val topP: Float = 0.9f,
    // Formal execution mode: PLAN never executes tools; BUILD uses the normal tool policy.
    val executionMode: AgentExecutionMode = AgentExecutionMode.BUILD,
    // Режим агента (работа с файлами устройства, встроенным браузером и Termux RUN_COMMAND)
    val agentModeEnabled: Boolean = true,
    val agentConfirmationMode: AgentConfirmationMode = AgentConfirmationMode.CONFIRM_DESTRUCTIVE,
    val isAgentDialogVisible: Boolean = false,
    val isBrowserVisible: Boolean = false,
    // Встроенный веб-чат DeepSeek (провайдер без API-ключа)
    val isDeepSeekWebVisible: Boolean = false,
    val deepSeekWebSeedPrompt: String = "",
    // v1.4.7: tool-loop в веб-чате DeepSeek (по умолчанию выключен)
    val deepSeekToolLoopEnabled: Boolean = false,
    val deepSeekEnabledTools: Set<String> = DeepSeekWebController.DEFAULT_SAFE_TOOLS,
    val deepSeekSkillsEnabled: Boolean = false,
    val browserSearchEngine: BrowserSearchEngine = BrowserSearchEngine.DUCKDUCKGO,
    val browserIncognitoMode: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val termuxStatus: TermuxStatus = TermuxStatus(isInstalled = false, hasRunPermission = false),
    val termuxTestOutput: String = "",
    val isTestingTermux: Boolean = false,
    val pendingToolApproval: PendingToolApproval? = null,
    val activeToolStatus: String? = null
) {
    val currentKeyMask: String
        get() = if (providerSelected && providerType != LLMProviderType.LOCAL_GGUF) {
            savedKeyMasks[providerType].orEmpty()
        } else {
            ""
        }

    val hasCurrentApiKey: Boolean
        get() = currentKeyMask.isNotEmpty()

    val activeSkillsCount: Int
        get() = skills.count { it.enabled }

    val isReadyToChat: Boolean
        get() {
            if (!providerSelected || providerType == LLMProviderType.LOCAL_GGUF) return false
            return when (providerType) {
                // Веб-провайдеру API-ключ не нужен: готовность определяет сессия на сайте
                LLMProviderType.DEEPSEEK_WEB -> true
                LLMProviderType.CUSTOM_OPENAI -> customBaseUrl.isNotBlank()
                else -> hasCurrentApiKey
            }
        }
}

class LLMViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val dbHelper = com.klischa.llmnotes.data.ChatDatabaseHelper(application)
    private val compactionCheckpointStore = AgentCompactionCheckpointStore(application)
    private val permissionGate = PermissionGate()
    private var openPfd: ParcelFileDescriptor? = null

    @Volatile
    private var isRemoteCancelled: Boolean = false

    @Volatile
    private var isLocalCancelled: Boolean = false

    @Volatile
    private var pendingApprovalDeferred: CompletableDeferred<ToolApprovalDecision>? = null

    private val generationEpoch = AtomicLong(0L)
    private var generationJob: Job? = null

    companion object {
        private const val TAG = "LLMViewModel"
        private const val AGENT_TOOL_TIMEOUT_MS = 30_000L
        private const val MAX_CONSECUTIVE_IDENTICAL_CALLS = 3
        private const val MAX_CONSECUTIVE_RECOVERIES = 2
        private const val TOOL_OUTPUT_RETENTION_MS = 7L * 24L * 60L * 60L * 1_000L
        private const val PREFS_NAME = "llm_app_prefs"
        private const val PREF_LAST_MODEL_PATH = "last_model_path"
        private const val PREF_LAST_MODEL_URI = "last_model_uri"
        private const val PREF_LAST_MODEL_NAME = "last_model_name"
        private const val PREF_AUTO_LOAD_ENABLED = "auto_load_enabled"
        private const val PREF_PROVIDER_TYPE = "provider_type"
        private const val PREF_LAST_CLOUD_PROVIDER = "last_cloud_provider_type"
        private const val PREF_LEGACY_PROVIDER_TYPE = "legacy_provider_type"
        private const val PREF_PROVIDER_MIGRATION_COMPLETED = "provider_migration_completed"
        private const val PREF_PROVIDER_PICKER_REQUESTED = "provider_picker_requested"
        // Local sampling fields are retained for compatibility but are never
        // copied into cloud request parameters in stage C.
        private const val CLOUD_TEMPERATURE = 0.6f
        private const val CLOUD_TOP_P = 0.9f
        private const val PREF_DEEPSEEK_MODEL = "deepseek_model"
        private const val PREF_OPENCODE_MODEL_GO = "opencode_model_go"
        private const val PREF_OPENCODE_MODEL_ZEN = "opencode_model_zen"
        private const val PREF_OPENROUTER_MODEL = "openrouter_model"
        private const val PREF_GROQ_MODEL = "groq_model"
        private const val PREF_CUSTOM_BASE_URL = "custom_openai_base_url"
        private const val PREF_THINKING_ENABLED = "thinking_enabled"
        private const val PREF_PLAN_ONLY_MODE = "plan_only_mode" // legacy preference
        private const val PREF_EXECUTION_MODE = "execution_mode"
        private const val PREF_AGENT_MODE_ENABLED = "agent_mode_enabled"
        private const val PREF_LOCAL_AGENT_MODE_ENABLED = "local_agent_mode_enabled"
        private const val PREF_AGENT_CONFIRM_MODE = "agent_confirm_mode"
        private const val PREF_BROWSER_SEARCH_ENGINE = "browser_search_engine"
        private const val PREF_BROWSER_INCOGNITO = "browser_incognito"
        private const val PREF_THEME_MODE = "theme_mode"
        private const val PREF_DS_TOOL_LOOP_ENABLED = "ds_tool_loop_enabled"
        private const val PREF_DS_ENABLED_TOOLS = "ds_enabled_tools"
        private const val PREF_DS_SKILLS_ENABLED = "ds_skills_enabled"
    }

    fun saveLastModelInfo(directPath: String?, uriStr: String?, displayName: String) {
        if (!LLMFlags.LOCAL_GGUF_ENABLED) return
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (directPath != null) {
                putString(PREF_LAST_MODEL_PATH, directPath)
            }
            if (uriStr != null) {
                putString(PREF_LAST_MODEL_URI, uriStr)
            }
            putString(PREF_LAST_MODEL_NAME, displayName)
            putBoolean(PREF_AUTO_LOAD_ENABLED, true)
            apply()
        }
    }

    fun tryAutoLoadLastModel() {
        // Stage C: retain old GGUF preferences but never restore or open a local model.
        if (!LLMFlags.LOCAL_GGUF_ENABLED) return
        // Автозагрузка только для локального провайдера и только если пользователь
        // не отключил её ранее (например, кнопкой «Выгрузить модель»).
        if (_uiState.value.providerType != LLMProviderType.LOCAL_GGUF) return
        if (_uiState.value.isModelLoaded || _uiState.value.isLoadingModel) return

        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_AUTO_LOAD_ENABLED, true)) return

        val lastPath = prefs.getString(PREF_LAST_MODEL_PATH, null)
        val lastUriStr = prefs.getString(PREF_LAST_MODEL_URI, null)
        val lastName = prefs.getString(PREF_LAST_MODEL_NAME, "модели") ?: "модели"

        // Приоритет 1: сохранённый прямой путь к файлу.
        if (!lastPath.isNullOrBlank()) {
            val file = File(lastPath)
            if (file.exists() && file.canRead() && file.length() > 0) {
                Log.i(TAG, "Автозагрузка сохранённой GGUF-модели: $lastName")
                _uiState.update {
                    it.copy(
                        isLoadingModel = true,
                        statusMessage = "Автозагрузка модели ($lastName)..."
                    )
                }
                loadModel(lastPath)
                return
            }
        }

        // Приоритет 2: сохранённый URI SAF.
        if (!lastUriStr.isNullOrBlank()) {
            try {
                val uri = Uri.parse(lastUriStr)
                Log.i(TAG, "Автозагрузка сохранённой GGUF-модели по URI: $lastName")
                _uiState.update {
                    it.copy(
                        isLoadingModel = true,
                        statusMessage = "Автозагрузка модели ($lastName)..."
                    )
                }
                loadModelUri(uri)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Не удалось выполнить автозагрузку по URI: ${e.message}")
            }
        }

        // Приоритет 3: ранее кэшированная модель во внутренней папке models.
        val modelsDir = File(getApplication<Application>().filesDir, "models")
        val cachedFile = modelsDir.listFiles()?.firstOrNull {
            it.extension.lowercase() == "gguf" && it.length() > 0
        }
        if (cachedFile != null) {
            Log.i(TAG, "Автозагрузка кэшированной GGUF-модели: ${cachedFile.name}")
            _uiState.update {
                it.copy(
                    isLoadingModel = true,
                    statusMessage = "Автозагрузка модели (${cachedFile.name})..."
                )
            }
            loadModel(cachedFile.absolutePath)
        }
    }

    init {
        loadChatSessions()
        initProviderSettings()
        cleanupRetainedToolOutputs(File(getApplication<Application>().filesDir, "tool-output"))
    }

    private fun buildIdleStatus(state: UiState): String {
        if (!state.providerSelected || state.providerType == LLMProviderType.LOCAL_GGUF) {
            return "Выберите облачный провайдер"
        }
        return when (state.providerType) {
            LLMProviderType.LOCAL_GGUF -> "Выберите облачный провайдер"
            LLMProviderType.CUSTOM_OPENAI ->
                if (state.customBaseUrl.isNotBlank()) {
                    "Свой API готов (${state.openCodeSelectedModel.ifBlank { "укажите модель" }})"
                } else {
                    "Укажите Base URL для своего OpenAI API"
                }
            else ->
                if (state.hasCurrentApiKey) {
                    "${state.providerType.displayName} готов (${state.openCodeSelectedModel})"
                } else {
                    "Укажите API-ключ для ${state.providerType.displayName}"
                }
        }
    }

    private fun modelPrefKeyFor(provider: LLMProviderType): String {
        return when (provider) {
            LLMProviderType.DEEPSEEK -> PREF_DEEPSEEK_MODEL
            LLMProviderType.OPENROUTER -> PREF_OPENROUTER_MODEL
            LLMProviderType.GROQ -> PREF_GROQ_MODEL
            LLMProviderType.OPENCODE_ZEN -> PREF_OPENCODE_MODEL_ZEN
            LLMProviderType.OPENCODE_GO -> PREF_OPENCODE_MODEL_GO
            LLMProviderType.LOCAL_GGUF -> ""
            else -> "model_${provider.name}"
        }
    }

    private fun agentModePreferenceKey(provider: LLMProviderType): String =
        if (provider == LLMProviderType.LOCAL_GGUF) {
            PREF_LOCAL_AGENT_MODE_ENABLED
        } else {
            PREF_AGENT_MODE_ENABLED
        }

    private fun agentModeForProvider(
        prefs: android.content.SharedPreferences,
        provider: LLMProviderType
    ): Boolean = prefs.getBoolean(
        agentModePreferenceKey(provider),
        provider != LLMProviderType.LOCAL_GGUF
    )

    private fun getSavedModelForProvider(prefs: android.content.SharedPreferences, provider: LLMProviderType): String {
        if (provider == LLMProviderType.LOCAL_GGUF) return ""
        val key = modelPrefKeyFor(provider)
        val fallback = OpenCodeClient.getDefaultModel(provider)
        return prefs.getString(key, null)?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun initProviderSettings() {
        val app = getApplication<Application>()
        // Переносим прежние открытые API-ключи в зашифрованный Android Keystore и удаляем plaintext
        SecureKeyStore.migrateLegacyPlaintextKeys(app)
        val keyMasks = SecureKeyStore.getAllKeyMasks(app)

        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val providerStr = prefs.getString(PREF_PROVIDER_TYPE, null)
        val isLegacyLocalProvider = providerStr?.trim()?.equals(
            LLMProviderType.LOCAL_GGUF.name,
            ignoreCase = true
        ) == true
        val customBaseUrl = prefs.getString(PREF_CUSTOM_BASE_URL, "") ?: ""
        val thinkingEnabled = prefs.getBoolean(PREF_THINKING_ENABLED, true)

        // A configured provider is not contacted during migration. A saved key,
        // a custom Base URL, or an existing DeepSeek Web session is sufficient
        // evidence that the user previously configured that cloud provider.
        val configuredCloudProviders = providerChoices().filter { candidate ->
            when (candidate) {
                LLMProviderType.CUSTOM_OPENAI -> customBaseUrl.isNotBlank()
                LLMProviderType.DEEPSEEK_WEB -> runCatching {
                    DeepSeekWebController(app).isLoggedIn()
                }.getOrDefault(false)
                else -> keyMasks[candidate].orEmpty().isNotEmpty()
            }
        }
        val provider = migrateProviderSelection(
            saved = providerStr,
            lastCloudProvider = prefs.getString(PREF_LAST_CLOUD_PROVIDER, null),
            configuredCloudProviders = configuredCloudProviders
        )
        val providerSelected = provider != null
        val placeholderProvider = provider ?: LLMProviderType.OPENROUTER
        val selectedModel = provider?.let { getSavedModelForProvider(prefs, it) }.orEmpty()
        val models = provider?.let { OpenCodeClient.getDefaultModels(it) }.orEmpty()
        val loadedSkills = SkillManager.loadSkills(app)
        val agentEnabled = provider?.let { agentModeForProvider(prefs, it) }
            ?: prefs.getBoolean(PREF_AGENT_MODE_ENABLED, true)

        // New installations use the formal enum preference. Keep the old boolean
        // as a migration fallback so existing PLAN users do not lose their mode.
        val savedExecutionMode = prefs.getString(PREF_EXECUTION_MODE, null)
        val executionMode = if (savedExecutionMode.isNullOrBlank()) {
            if (prefs.getBoolean(PREF_PLAN_ONLY_MODE, false)) {
                AgentExecutionMode.PLAN
            } else {
                AgentExecutionMode.BUILD
            }
        } else {
            try {
                AgentExecutionMode.valueOf(savedExecutionMode.orEmpty())
            } catch (_: Exception) {
                // Fail closed if a preference is corrupt; never enable tools by accident.
                AgentExecutionMode.PLAN
            }
        }
        val confirmStr = prefs.getString(PREF_AGENT_CONFIRM_MODE, AgentConfirmationMode.CONFIRM_DESTRUCTIVE.name)
        val confirmMode = try {
            AgentConfirmationMode.valueOf(confirmStr ?: "")
        } catch (_: Exception) {
            AgentConfirmationMode.CONFIRM_DESTRUCTIVE
        }
        val savedEngineStr = prefs.getString(PREF_BROWSER_SEARCH_ENGINE, BrowserSearchEngine.DUCKDUCKGO.id)
        val browserEngine = BrowserSearchEngine.fromString(savedEngineStr) ?: BrowserSearchEngine.DUCKDUCKGO
        val browserIncognito = prefs.getBoolean(PREF_BROWSER_INCOGNITO, false)
        val themeMode = try {
            ThemeMode.valueOf(prefs.getString(PREF_THEME_MODE, ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
        } catch (_: Exception) {
            ThemeMode.SYSTEM
        }
        val dsToolLoop = prefs.getBoolean(PREF_DS_TOOL_LOOP_ENABLED, false)
        val dsSkills = prefs.getBoolean(PREF_DS_SKILLS_ENABLED, false)
        val dsToolsRaw = prefs.getStringSet(PREF_DS_ENABLED_TOOLS, null)
        val dsTools = dsToolsRaw
            ?.filter { it in DeepSeekWebController.ALL_TOOLS }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: DeepSeekWebController.DEFAULT_SAFE_TOOLS
        AgentBrowserEngine.initSettings(browserEngine, browserIncognito)
        val termuxStatus = TermuxBridge.checkStatus(app)

        val migrationCompleted = prefs.getBoolean(PREF_PROVIDER_MIGRATION_COMPLETED, false)
        // Preserve the old value for diagnostics/rollback, while the active
        // preference no longer contains LOCAL_GGUF. No GGUF path, URI, or
        // local parameter is removed by this migration.
        val editor = prefs.edit()
        if (isLegacyLocalProvider) {
            editor.putString(PREF_LEGACY_PROVIDER_TYPE, providerStr)
        }
        if (provider != null) {
            editor.putString(PREF_PROVIDER_TYPE, provider.name)
            editor.putString(PREF_LAST_CLOUD_PROVIDER, provider.name)
        } else {
            editor.putString(PREF_PROVIDER_TYPE, "")
        }
        editor.putBoolean(PREF_PROVIDER_MIGRATION_COMPLETED, true)
        editor.apply()

        val pickerRequested = prefs.getBoolean(PREF_PROVIDER_PICKER_REQUESTED, false)
        val shouldOpenPicker = !providerSelected &&
            (pickerRequested || !migrationCompleted || isLegacyLocalProvider)
        if (providerSelected && pickerRequested) {
            prefs.edit().remove(PREF_PROVIDER_PICKER_REQUESTED).apply()
        }

        _uiState.update { current ->
            val updated = current.copy(
                providerType = placeholderProvider,
                providerSelected = providerSelected,
                savedKeyMasks = keyMasks,
                customBaseUrl = customBaseUrl,
                openCodeSelectedModel = selectedModel,
                openCodeAvailableModels = models,
                isProviderDialogVisible = shouldOpenPicker,
                isModelLoaded = false,
                isLoadingModel = false,
                modelPath = "",
                localModelInfo = null,
                localModelErrorCode = "",
                thinkingEnabled = thinkingEnabled,
                executionMode = executionMode,
                skills = loadedSkills,
                agentModeEnabled = agentEnabled,
                agentConfirmationMode = confirmMode,
                browserSearchEngine = browserEngine,
                browserIncognitoMode = browserIncognito,
                themeMode = themeMode,
                deepSeekToolLoopEnabled = dsToolLoop,
                deepSeekEnabledTools = dsTools,
                deepSeekSkillsEnabled = dsSkills,
                termuxStatus = termuxStatus
            )
            updated.copy(statusMessage = buildIdleStatus(updated))
        }
    }

    // ==================== Встроенный браузер агента ====================

    fun setBrowserVisible(visible: Boolean) {
        _uiState.update { it.copy(isBrowserVisible = visible) }
    }

    // ==================== Встроенный веб-чат DeepSeek (без API-ключа) ====================

    fun setDeepSeekWebVisible(visible: Boolean) {
        _uiState.update {
            it.copy(
                isDeepSeekWebVisible = visible,
                // два WebView одновременно не монтируем
                isBrowserVisible = if (visible) false else it.isBrowserVisible,
                deepSeekWebSeedPrompt = if (visible) it.deepSeekWebSeedPrompt else ""
            )
        }
    }

    /**
     * Возврат из полноэкранного веб-чата в нативную ленту.
     *
     * Закрывает веб-экран и просит скрытый хост перечитать страницу с текущими
     * куками. Сообщения, отправленные сразу после возврата, уходят уже в фоновый
     * WebView; увеличенное окно ожидания в [startHiddenWebExchange] даёт странице
     * время дорисоваться, чтобы форма не осталась пустой.
     */
    fun returnToChatFromWeb() {
        DeepSeekWebBridge.requestReload()
        _uiState.update {
            it.copy(
                isDeepSeekWebVisible = false,
                deepSeekWebSeedPrompt = "",
                statusMessage = "Веб-чат свёрнут: DeepSeek перечитывает страницу в фоне…"
            )
        }
    }

    /** v1.4.7: главный переключатель tool-loop в веб-чате DeepSeek. */
    fun setDeepSeekToolLoopEnabled(enabled: Boolean) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(PREF_DS_TOOL_LOOP_ENABLED, enabled).apply()
        _uiState.update {
            it.copy(
                deepSeekToolLoopEnabled = enabled,
                statusMessage = if (enabled)
                    "🔧 Инструменты в веб-чате включены: ответы DeepSeek будут уходить с данными инструментов"
                else
                    "Веб-чат DeepSeek: обычный режим без инструментов"
            )
        }
    }

    /** v1.4.7: включение/отключение отдельного инструмента в tool-loop. */
    fun setDeepSeekToolEnabled(tool: String, enabled: Boolean) {
        if (tool !in DeepSeekWebController.ALL_TOOLS) return
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = _uiState.value.deepSeekEnabledTools.toMutableSet()
        if (enabled) next.add(tool) else next.remove(tool)
        prefs.edit().putStringSet(PREF_DS_ENABLED_TOOLS, next).apply()
        _uiState.update { it.copy(deepSeekEnabledTools = next.toSet()) }
    }

    /** v1.4.7: передавать ли активные скиллы в промпт веб-чата. */
    fun setDeepSeekSkillsEnabled(enabled: Boolean) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(PREF_DS_SKILLS_ENABLED, enabled).apply()
        _uiState.update { it.copy(deepSeekSkillsEnabled = enabled) }
    }

    /**
     * Сохраняет ответ, снятый из веб-чата DeepSeek, как обычное сообщение ассистента
     * в текущий чат (или в новый, если чата ещё нет).
     */
    fun saveDeepSeekWebAnswer(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val state = _uiState.value
        val message = ChatMessage(role = MessageRole.ASSISTANT, text = clean)

        viewModelScope.launch(Dispatchers.IO) {
            val chatId = state.currentChatId.ifBlank {
                val newId = UUID.randomUUID().toString()
                dbHelper.createSession(newId, clean.take(40).replace("\n", " "))
                newId
            }
            dbHelper.saveMessage(chatId, message)
            withContext(Dispatchers.Main) {
                _uiState.update {
                    it.copy(
                        currentChatId = chatId,
                        messages = it.messages + message,
                        statusMessage = "🐳 Ответ DeepSeek сохранён в чат"
                    )
                }
            }
        }
    }

    fun setBrowserSearchEngine(engine: BrowserSearchEngine) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(PREF_BROWSER_SEARCH_ENGINE, engine.id).apply()
        AgentBrowserEngine.setSearchEngine(engine)
        _uiState.update {
            it.copy(
                browserSearchEngine = engine,
                statusMessage = "🌐 Поисковик браузера: ${engine.displayName}"
            )
        }
    }

    fun setBrowserIncognitoMode(enabled: Boolean) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(PREF_BROWSER_INCOGNITO, enabled).apply()
        AgentBrowserEngine.setIncognitoMode(enabled)
        _uiState.update {
            it.copy(
                browserIncognitoMode = enabled,
                statusMessage = if (enabled) "🕵️ Браузер: режим Инкогнито включён" else "🌐 Браузер: сохранение сессий включено"
            )
        }
    }

    fun setBrowserDesktopMode(enabled: Boolean) {
        AgentBrowserEngine.setDesktopMode(enabled)
    }

    fun toggleBrowserTranslation() {
        viewModelScope.launch(Dispatchers.IO) {
            val engineState = AgentBrowserEngine.state.value
            val msg = if (engineState.pageTranslated) {
                val ok = AgentBrowserEngine.restoreOriginalPage(getApplication())
                if (ok) "↩️ Показан оригинал страницы" else "⚠️ Не удалось вернуть оригинал"
            } else {
                val res = AgentBrowserEngine.translatePage(getApplication(), "ru")
                if (res.ok) "🌐 ${res.summary}" else "⚠️ ${res.summary}"
            }
            _uiState.update { it.copy(statusMessage = msg) }
        }
    }

    fun downloadCurrentBrowserPage() {
        val started = AgentBrowserEngine.downloadCurrentPage(getApplication())
        _uiState.update {
            it.copy(
                statusMessage = if (started) "⬇️ Скачивание файла…" else "⚠️ Нечего скачивать: страница не открыта"
            )
        }
    }

    fun clearBrowserData() {
        AgentBrowserEngine.clearBrowsingData()
        _uiState.update { it.copy(statusMessage = "🧹 Куки, кэш и история браузера очищены") }
    }

    fun attachBrowserScreenshotToChat() {
        viewModelScope.launch(Dispatchers.IO) {
            val captured = AgentBrowserEngine.captureScreenshotForChat(getApplication())
            if (captured == null) {
                _uiState.update { it.copy(statusMessage = "⚠️ Не удалось снять скриншот страницы") }
                return@launch
            }
            val (b64, w, h) = captured
            val host = AgentBrowserEngine.state.value.shortHost.ifBlank { "browser" }
            val pageUrl = AgentBrowserEngine.state.value.currentUrl
            val doc = AttachedDoc(
                name = "screenshot_$host.jpg",
                sizeBytes = (b64.length * 3L) / 4L,
                content = "Скриншот страницы из встроенного браузера ($pageUrl, ${w}x${h}).",
                path = null,
                mimeType = "image/jpeg",
                category = AttachmentCategory.IMAGE,
                imageBase64 = b64,
                imageWidth = w,
                imageHeight = h,
                summaryBadge = "🌐 ${w}x${h}"
            )
            _uiState.update {
                it.copy(
                    attachedDoc = doc,
                    attachedDocs = it.attachedDocs + doc,
                    isBrowserVisible = false,
                    statusMessage = "📸 Скриншот $host (${w}x${h}) прикреплён к сообщению"
                )
            }
        }
    }

    fun attachBrowserTextToChat() {
        viewModelScope.launch(Dispatchers.IO) {
            val extracted = AgentBrowserEngine.extractTextForChat(getApplication())
            if (extracted == null) {
                _uiState.update { it.copy(statusMessage = "⚠️ Нет открытой страницы для извлечения текста") }
                return@launch
            }
            val (title, text) = extracted
            val safeName = title.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").take(32).ifBlank { "page" }
            val doc = AttachedDoc(
                name = "$safeName.txt",
                sizeBytes = text.toByteArray(Charsets.UTF_8).size.toLong(),
                content = text,
                path = null,
                mimeType = "text/plain",
                category = AttachmentCategory.TEXT,
                summaryBadge = "🌐 Веб-страница"
            )
            _uiState.update {
                it.copy(
                    attachedDoc = doc,
                    attachedDocs = it.attachedDocs + doc,
                    isBrowserVisible = false,
                    statusMessage = "📄 Текст страницы «${title.take(32)}» прикреплён к сообщению"
                )
            }
        }
    }

    fun setThinkingEnabled(enabled: Boolean) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(PREF_THINKING_ENABLED, enabled).apply()
        _uiState.update {
            it.copy(
                thinkingEnabled = enabled,
                statusMessage = if (enabled) {
                    "💭 Режим размышления включён"
                } else {
                    "⚡ Режим размышления отключён (быстрые прямые ответы)"
                }
            )
        }
    }

    fun toggleThinkingEnabled() {
        setThinkingEnabled(!_uiState.value.thinkingEnabled)
    }

    fun setExecutionMode(mode: AgentExecutionMode) {
        getApplication<Application>()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_EXECUTION_MODE, mode.name)
            .remove(PREF_PLAN_ONLY_MODE)
            .apply()
        _uiState.update { it.copy(executionMode = mode) }
    }

    fun toggleExecutionMode() {
        val nextMode = if (_uiState.value.executionMode == AgentExecutionMode.PLAN) {
            AgentExecutionMode.BUILD
        } else {
            AgentExecutionMode.PLAN
        }
        setExecutionMode(nextMode)
    }

    // ==================== Скиллы (Skills / SKILL.md) ====================

    fun setSkillsDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(isSkillsDialogVisible = visible, skillStatusMessage = "") }
        if (visible && _uiState.value.remoteSkillsCatalog.size <= SkillManager.CURATED_REMOTE_SKILLS.size) {
            refreshOnlineSkillsCatalog()
        }
    }

    fun toggleSkillEnabled(skillId: String, enabled: Boolean) {
        val updated = _uiState.value.skills.map { s ->
            if (s.id == skillId) s.copy(enabled = enabled) else s
        }
        SkillManager.saveSkills(getApplication(), updated)
        val count = updated.count { it.enabled }
        _uiState.update {
            it.copy(
                skills = updated,
                statusMessage = if (count > 0) "🧩 Активных скиллов: $count" else "Скиллы отключены"
            )
        }
    }

    fun deleteSkill(skillId: String) {
        val target = _uiState.value.skills.find { it.id == skillId } ?: return
        if (target.source == "builtin") return
        val updated = _uiState.value.skills.filterNot { it.id == skillId }
        SkillManager.saveSkills(getApplication(), updated)
        _uiState.update {
            it.copy(
                skills = updated,
                skillStatusMessage = "Скилл «${target.name}» удалён"
            )
        }
    }

    fun saveCustomSkill(
        existingId: String?,
        name: String,
        slug: String,
        description: String,
        instructions: String
    ) {
        val cleanName = name.trim()
        val cleanInstr = instructions.trim()
        if (cleanName.isBlank() || cleanInstr.isBlank()) return
        val cleanSlug = SkillManager.toSlug(slug.ifBlank { cleanName })
        val cleanDesc = description.trim().ifBlank { cleanInstr.lineSequence().firstOrNull()?.take(120).orEmpty() }

        val current = _uiState.value.skills
        val updated = if (existingId != null && current.any { it.id == existingId }) {
            current.map { s ->
                if (s.id == existingId) {
                    s.copy(
                        name = cleanName,
                        slug = cleanSlug,
                        description = cleanDesc,
                        instructions = cleanInstr,
                        updatedAt = System.currentTimeMillis()
                    )
                } else s
            }
        } else {
            val created = AgentSkill(
                id = "custom_${UUID.randomUUID().toString().take(8)}",
                name = cleanName,
                slug = cleanSlug,
                description = cleanDesc,
                instructions = cleanInstr,
                source = "custom",
                enabled = true,
                updatedAt = System.currentTimeMillis()
            )
            current + created
        }

        SkillManager.saveSkills(getApplication(), updated)
        _uiState.update {
            it.copy(
                skills = updated,
                skillStatusMessage = "✅ Скилл «$cleanName» сохранён и включён"
            )
        }
    }

    fun installSkillFromUrl(url: String, onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        if (_uiState.value.isFetchingSkill) return
        _uiState.update { it.copy(isFetchingSkill = true, skillStatusMessage = "Загрузка SKILL.md...") }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val installed = SkillManager.fetchSkillFromUrl(url)
                val current = _uiState.value.skills
                // Если скилл с таким же sourceUrl или slug (не встроенный) уже есть — обновляем его
                val existingIdx = current.indexOfFirst {
                    it.source != "builtin" && (
                        (!installed.sourceUrl.isNullOrBlank() && it.sourceUrl == installed.sourceUrl) ||
                            it.slug.equals(installed.slug, ignoreCase = true)
                        )
                }
                val updated = if (existingIdx >= 0) {
                    current.toMutableList().apply {
                        this[existingIdx] = installed.copy(id = current[existingIdx].id)
                    }
                } else {
                    current + installed
                }
                SkillManager.saveSkills(getApplication(), updated)
                val msg = "✅ Скилл «${installed.name}» (/${installed.slug}) установлен и включён"
                _uiState.update {
                    it.copy(
                        skills = updated,
                        isFetchingSkill = false,
                        skillStatusMessage = msg,
                        statusMessage = msg
                    )
                }
                withContext(Dispatchers.Main) { onDone(true, msg) }
            } catch (e: Exception) {
                val err = "⚠️ Ошибка загрузки скилла: ${e.message ?: "проверьте ссылку"}"
                _uiState.update {
                    it.copy(
                        isFetchingSkill = false,
                        skillStatusMessage = err
                    )
                }
                withContext(Dispatchers.Main) { onDone(false, err) }
            }
        }
    }

    fun importSkillFromUri(uri: Uri, onDone: (Boolean, String) -> Unit = { _, _ -> }) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val (displayName, _) = queryUriMetadata(getApplication<Application>().contentResolver, uri)
                val imported = SkillManager.importSkillFromUri(getApplication(), uri, displayName)
                val updated = _uiState.value.skills + imported
                SkillManager.saveSkills(getApplication(), updated)
                val msg = "✅ Импортирован скилл «${imported.name}» (/${imported.slug})"
                _uiState.update {
                    it.copy(
                        skills = updated,
                        skillStatusMessage = msg,
                        statusMessage = msg
                    )
                }
                withContext(Dispatchers.Main) { onDone(true, msg) }
            } catch (e: Exception) {
                val err = "⚠️ Не удалось импортировать файл: ${e.message}"
                _uiState.update { it.copy(skillStatusMessage = err) }
                withContext(Dispatchers.Main) { onDone(false, err) }
            }
        }
    }

    fun refreshOnlineSkillsCatalog() {
        if (_uiState.value.isFetchingSkillCatalog) return
        _uiState.update { it.copy(isFetchingSkillCatalog = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val catalog = SkillManager.fetchOnlineCatalog()
            _uiState.update {
                it.copy(
                    remoteSkillsCatalog = catalog,
                    isFetchingSkillCatalog = false
                )
            }
        }
    }

    // ==================== Очередь дополнений во время генерации ====================

    fun enqueueFollowUp(userText: String = _uiState.value.inputText) {
        val state = _uiState.value
        val attachList = if (state.attachedDocs.isNotEmpty()) state.attachedDocs
            else listOfNotNull(state.attachedDoc)
        val attached = attachList.firstOrNull()
        val cleanText = userText.trim()
        if (cleanText.isEmpty() && attached == null) return

        val finalText = cleanText.ifEmpty {
            when (attached?.category) {
                AttachmentCategory.IMAGE -> "Дополнение: опиши и проанализируй изображение (${attached.name})"
                AttachmentCategory.PDF -> "Дополнение: проанализируй PDF (${attached.name})"
                else -> "Дополнение: проанализируй прикреплённый файл (${attached?.name ?: "файл"})"
            }
        }
        val item = QueuedFollowUp(text = finalText, attachedDoc = attached, attachedDocs = attachList)
        _uiState.update { current ->
            val newQueue = current.queuedFollowUps + item
            current.copy(
                inputText = "",
                attachedDoc = null,
                attachedDocs = emptyList(),
                queuedFollowUps = newQueue,
                statusMessage = "🕒 Дополнение в очереди (${newQueue.size}) — отправится после текущего ответа"
            )
        }
    }

    fun removeQueuedFollowUp(id: String) {
        _uiState.update { current ->
            val newQueue = current.queuedFollowUps.filterNot { it.id == id }
            current.copy(
                queuedFollowUps = newQueue,
                statusMessage = if (newQueue.isEmpty() && !current.isGenerating) buildIdleStatus(current) else current.statusMessage
            )
        }
    }

    fun editQueuedFollowUp(id: String) {
        val target = _uiState.value.queuedFollowUps.find { it.id == id } ?: return
        _uiState.update { current ->
            val mergedInput = if (current.inputText.isBlank()) target.text else "${current.inputText.trim()}\n${target.text}"
            current.copy(
                inputText = mergedInput,
                attachedDoc = target.attachedDoc ?: current.attachedDoc,
                queuedFollowUps = current.queuedFollowUps.filterNot { it.id == id }
            )
        }
    }

    fun clearQueuedFollowUps() {
        _uiState.update { current ->
            current.copy(
                queuedFollowUps = emptyList(),
                statusMessage = if (!current.isGenerating) buildIdleStatus(current) else current.statusMessage
            )
        }
    }

    fun sendNextQueuedNow() {
        val state = _uiState.value
        if (state.isGenerating || state.queuedFollowUps.isEmpty()) return
        val next = state.queuedFollowUps.first()
        _uiState.update { it.copy(queuedFollowUps = it.queuedFollowUps.drop(1)) }
        sendMessage(
            userText = next.text,
            explicitAttachment = next.attachedDoc,
            useCurrentUiAttachment = false
        )
    }

    private fun dispatchNextQueuedFollowUp(expectedChatId: String) {
        viewModelScope.launch(Dispatchers.Main) {
            val state = _uiState.value
            if (state.isGenerating) return@launch
            if (state.currentChatId != expectedChatId) return@launch
            if (state.queuedFollowUps.isEmpty()) return@launch
            val next = state.queuedFollowUps.first()
            _uiState.update { it.copy(queuedFollowUps = it.queuedFollowUps.drop(1)) }
            sendMessage(
                userText = next.text,
                explicitAttachment = next.attachedDoc,
                useCurrentUiAttachment = false
            )
        }
    }

    fun setAgentModeEnabled(enabled: Boolean) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val preferenceKey = agentModePreferenceKey(_uiState.value.providerType)
        prefs.edit().putBoolean(preferenceKey, enabled).apply()
        _uiState.update {
            it.copy(
                agentModeEnabled = enabled,
                statusMessage = if (enabled) "🤖 Режим агента включён (файлы и Termux)" else "Режим агента выключен (обычный чат)"
            )
        }
    }

    fun setAgentConfirmationMode(mode: AgentConfirmationMode) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(PREF_AGENT_CONFIRM_MODE, mode.name).apply()
        _uiState.update {
            it.copy(
                agentConfirmationMode = mode,
                statusMessage = "Подтверждение агента: ${mode.title}"
            )
        }
    }

    fun setAgentDialogVisible(visible: Boolean) {
        if (visible) {
            refreshTermuxStatus()
        }
        _uiState.update { it.copy(isAgentDialogVisible = visible) }
    }

    fun refreshTermuxStatus() {
        val status = TermuxBridge.checkStatus(getApplication())
        _uiState.update { it.copy(termuxStatus = status) }
    }

    fun approveToolCall() {
        completeToolApproval(ToolApprovalDecision.APPROVE_ONCE)
    }

    fun approveToolCallForSession() {
        completeToolApproval(ToolApprovalDecision.APPROVE_SESSION)
    }

    fun approveToolCallForFolder() {
        completeToolApproval(ToolApprovalDecision.APPROVE_FOLDER)
    }

    fun denyToolCall() {
        completeToolApproval(ToolApprovalDecision.DENY)
    }

    private fun completeToolApproval(decision: ToolApprovalDecision) {
        val deferred = pendingApprovalDeferred ?: return
        pendingApprovalDeferred = null
        _uiState.update { it.copy(pendingToolApproval = null) }
        deferred.complete(decision)
    }

    fun testTermuxConnection() {
        if (_uiState.value.isTestingTermux) return
        refreshTermuxStatus()
        _uiState.update { it.copy(isTestingTermux = true, termuxTestOutput = "Выполняю тестовую команду в Termux...") }
        viewModelScope.launch(Dispatchers.IO) {
            val res = TermuxBridge.runCommand(
                context = getApplication(),
                command = "echo \"Termux OK | $(uname -m) | bash $(bash --version | head -n1 | cut -d' ' -f4)\"",
                workdir = AgentTools.storageRootCanonical(),
                timeoutSeconds = 15
            )
            val msg = if (res.success) {
                "✅ ${res.stdout.trim()}"
            } else {
                "⚠️ ${res.errorMessage ?: res.stderr.ifBlank { "Код выхода: ${res.exitCode}" }}"
            }
            _uiState.update {
                it.copy(
                    isTestingTermux = false,
                    termuxTestOutput = msg,
                    termuxStatus = TermuxBridge.checkStatus(getApplication())
                )
            }
        }
    }

    fun setProviderType(type: LLMProviderType) {
        if (type == LLMProviderType.LOCAL_GGUF) {
            _uiState.update {
                it.copy(
                    statusMessage = "Выберите облачный провайдер",
                    isProviderDialogVisible = true
                )
            }
            return
        }
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(PREF_PROVIDER_TYPE, type.name)
            .putString(PREF_LAST_CLOUD_PROVIDER, type.name)
            .putBoolean(PREF_PROVIDER_MIGRATION_COMPLETED, true)
            .remove(PREF_PROVIDER_PICKER_REQUESTED)
            .apply()

        val selectedModel = getSavedModelForProvider(prefs, type)
        val defaultModels = OpenCodeClient.getDefaultModels(type)

        _uiState.update { current ->
            val updated = current.copy(
                providerType = type,
                providerSelected = true,
                openCodeSelectedModel = selectedModel,
                openCodeAvailableModels = defaultModels,
                agentModeEnabled = agentModeForProvider(prefs, type),
                isModelLoaded = false,
                isLoadingModel = false
            )
            updated.copy(statusMessage = buildIdleStatus(updated))
        }

        if (_uiState.value.hasCurrentApiKey ||
            (type == LLMProviderType.CUSTOM_OPENAI && _uiState.value.customBaseUrl.isNotBlank())
        ) {
            fetchRemoteModels()
        }
    }

    /**
     * Шифрует API-ключ в Android Keystore (SecureKeyStore) и сохраняет в UiState ТОЛЬКО маску.
     */
    fun saveProviderApiKey(rawKey: String, provider: LLMProviderType = _uiState.value.providerType) {
        if (provider == LLMProviderType.LOCAL_GGUF) return
        if (!_uiState.value.providerSelected && provider == _uiState.value.providerType) return
        val cleanKey = rawKey.trim()
        val app = getApplication<Application>()
        if (cleanKey.isEmpty()) {
            SecureKeyStore.deleteKey(app, provider)
        } else {
            SecureKeyStore.saveKey(app, provider, cleanKey)
        }
        val mask = SecureKeyStore.getKeyMask(app, provider)
        _uiState.update { current ->
            val updatedMasks = if (mask.isEmpty()) {
                current.savedKeyMasks - provider
            } else {
                current.savedKeyMasks + (provider to mask)
            }
            val updated = current.copy(savedKeyMasks = updatedMasks)
            updated.copy(
                statusMessage = if (mask.isNotEmpty()) {
                    "🔒 API-ключ ${provider.displayName} зашифрован и сохранён"
                } else {
                    buildIdleStatus(updated)
                }
            )
        }
        if (cleanKey.isNotEmpty() && provider == _uiState.value.providerType) {
            fetchRemoteModels()
        }
    }

    fun deleteProviderApiKey(provider: LLMProviderType = _uiState.value.providerType) {
        if (provider == LLMProviderType.LOCAL_GGUF) return
        SecureKeyStore.deleteKey(getApplication(), provider)
        _uiState.update { current ->
            val updated = current.copy(savedKeyMasks = current.savedKeyMasks - provider)
            updated.copy(statusMessage = "API-ключ ${provider.displayName} удалён")
        }
    }

    fun setCustomBaseUrl(url: String) {
        val clean = url.trim()
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(PREF_CUSTOM_BASE_URL, clean).apply()
        _uiState.update { current ->
            val updated = current.copy(customBaseUrl = clean)
            updated.copy(statusMessage = buildIdleStatus(updated))
        }
    }

    fun setOpenCodeSelectedModel(model: String) {
        if (!_uiState.value.providerSelected || _uiState.value.providerType == LLMProviderType.LOCAL_GGUF) return
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = modelPrefKeyFor(_uiState.value.providerType)
        if (key.isNotEmpty()) {
            prefs.edit().putString(key, model).apply()
        }
        _uiState.update {
            it.copy(
                openCodeSelectedModel = model,
                statusMessage = "${it.providerType.displayName}: выбрана модель $model"
            )
        }
    }

    fun fetchRemoteModels() {
        val state = _uiState.value
        val provider = state.providerType
        if (!state.providerSelected || provider == LLMProviderType.LOCAL_GGUF) return
        if (provider.requiresApiKey && !state.hasCurrentApiKey) return
        if (provider == LLMProviderType.CUSTOM_OPENAI && state.customBaseUrl.isBlank()) return

        val customUrl = state.customBaseUrl
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isFetchingModels = true) }
            val decryptedKey = SecureKeyStore.getKey(getApplication(), provider)
            val models = OpenCodeClient.fetchModels(provider, decryptedKey, customUrl)
            _uiState.update {
                it.copy(
                    isFetchingModels = false,
                    openCodeAvailableModels = models
                )
            }
        }
    }

    fun setProviderDialogVisible(visible: Boolean) {
        _uiState.update { it.copy(isProviderDialogVisible = visible) }
    }

    fun setTodoSheetVisible(visible: Boolean) {
        val chatId = _uiState.value.currentChatId
        val todos = if (visible && chatId.isNotBlank()) dbHelper.getTodos(chatId) else _uiState.value.todos
        _uiState.update { it.copy(todos = todos, isTodoSheetVisible = visible) }
    }

    private fun todoSnapshot(chatId: String): List<TodoItem> =
        if (chatId.isBlank()) emptyList() else dbHelper.getTodos(chatId)

    private fun loadChatSessions() {
        val sessions = dbHelper.getAllSessions()
        if (sessions.isEmpty()) {
            val newId = UUID.randomUUID().toString()
            val newSession = dbHelper.createSession(newId, "Новый чат")
            _uiState.update {
                it.copy(
                    currentChatId = newId,
                    chatSessions = listOf(newSession),
                    messages = emptyList(),
                    todos = emptyList()
                )
            }
        } else {
            val current = sessions.first()
            val msgs = dbHelper.getMessages(current.id)
            _uiState.update {
                it.copy(
                    currentChatId = current.id,
                    chatSessions = sessions,
                    messages = msgs,
                    todos = todoSnapshot(current.id)
                )
            }
        }
    }

    fun createNewChat() {
        if (_uiState.value.isGenerating) {
            stopGeneration()
        }
        val newId = UUID.randomUUID().toString()
        val newSession = dbHelper.createSession(newId, "Новый чат")
        val updatedList = listOf(newSession) + _uiState.value.chatSessions.filter { it.id != newId }
        _uiState.update {
            it.copy(
                currentChatId = newId,
                chatSessions = updatedList,
                messages = emptyList(),
                todos = emptyList(),
                queuedFollowUps = emptyList(),
                statusMessage = if (it.isReadyToChat) "Новый диалог создан" else buildIdleStatus(it)
            )
        }
    }

    fun selectChat(chatId: String) {
        if (chatId == _uiState.value.currentChatId) return
        if (_uiState.value.isGenerating) {
            stopGeneration()
        }
        val msgs = dbHelper.getMessages(chatId)
        _uiState.update {
            it.copy(
                currentChatId = chatId,
                messages = msgs,
                todos = todoSnapshot(chatId),
                queuedFollowUps = emptyList(),
                statusMessage = if (it.isReadyToChat) "Диалог загружен" else buildIdleStatus(it)
            )
        }
    }

    fun deleteChat(chatId: String) {
        val wasActive = chatId == _uiState.value.currentChatId
        if (_uiState.value.isGenerating && wasActive) {
            stopGeneration()
        }
        dbHelper.deleteSession(chatId)
        compactionCheckpointStore.clear(chatId)
        permissionGate.clearChat(chatId)
        val sessions = dbHelper.getAllSessions()
        if (sessions.isEmpty()) {
            createNewChat()
        } else {
            val nextSession = sessions.first()
            val msgs = dbHelper.getMessages(nextSession.id)
            _uiState.update {
                it.copy(
                    currentChatId = nextSession.id,
                    chatSessions = sessions,
                    messages = msgs,
                    todos = todoSnapshot(nextSession.id),
                    queuedFollowUps = if (wasActive) emptyList() else it.queuedFollowUps
                )
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        generationEpoch.incrementAndGet()
        generationJob?.cancel()
        generationJob = null
        isRemoteCancelled = true
        isLocalCancelled = true
        pendingApprovalDeferred?.complete(ToolApprovalDecision.DENY)
        pendingApprovalDeferred = null
        permissionGate.clear()
        TermuxBridge.cancelAllPending()
        openPfd?.close()
        openPfd = null
    }

    fun attachFile(name: String, sizeBytes: Long, content: String, path: String? = null) {
        attachParsedDoc(
            AttachedDoc(
                name = name,
                sizeBytes = sizeBytes,
                content = content,
                path = path,
                summaryBadge = UniversalFileParser.formatSize(sizeBytes)
            )
        )
    }

    fun setThemeMode(mode: ThemeMode) {
        val prefs = getApplication<Application>().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(PREF_THEME_MODE, mode.name).apply()
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun attachParsedDoc(doc: AttachedDoc) {
        _uiState.update { current ->
            val list = current.attachedDocs + doc
            current.copy(
                attachedDocs = list,
                attachedDoc = doc,
                statusMessage = if (list.size > 1) {
                    "📎 Прикреплено файлов: ${list.size} (последний: ${doc.name})"
                } else {
                    "${doc.category.emoji} Прикреплён файл: ${doc.name}" +
                        if (doc.summaryBadge.isNotBlank()) " (${doc.summaryBadge})" else ""
                }
            )
        }
    }

    fun removeAttachmentAt(index: Int) {
        _uiState.update { current ->
            val list = current.attachedDocs.toMutableList()
            if (index in list.indices) list.removeAt(index)
            current.copy(
                attachedDocs = list,
                attachedDoc = list.lastOrNull(),
                statusMessage = if (list.isEmpty()) "Вложения удалены" else "📎 Осталось файлов: ${list.size}"
            )
        }
    }

    fun clearAttachments() {
        _uiState.update { it.copy(attachedDocs = emptyList(), attachedDoc = null) }
    }

    /**
     * Универсальное асинхронное прикрепление файла ЛЮБОГО формата по content:// URI
     * (скриншоты, фото, PDF, DOCX/XLSX/PPTX, EPUB/FB2/RTF, ZIP/APK, аудио, видео, текст, бинарники).
     */
    fun attachUri(uri: Uri, directPath: String? = null, onError: ((String) -> Unit)? = null) {
        _uiState.update { it.copy(statusMessage = "Чтение и обработка файла...") }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val parsed = UniversalFileParser.parseUri(getApplication(), uri, directPath)
                attachParsedDoc(parsed)
            } catch (e: Exception) {
                Log.e(TAG, "Ошибка прикрепления файла: ${e.message}", e)
                val msg = "Ошибка чтения файла: ${e.message ?: "неизвестная ошибка"}"
                _uiState.update { it.copy(statusMessage = msg) }
                onError?.invoke(msg)
            }
        }
    }

    fun clearAttachment() {
        _uiState.update { it.copy(attachedDoc = null, attachedDocs = emptyList()) }
    }

    fun saveCodeBlock(code: String, suggestedName: String? = null, language: String? = null): File {
        return FileStorageManager.saveCodeToDownloads(getApplication(), code, suggestedName, language)
    }

    fun updateInputText(text: String) {
        _uiState.update { it.copy(inputText = text) }
    }

    fun updateSystemPrompt(newPrompt: String) {
        _uiState.update { it.copy(systemPrompt = newPrompt) }
    }

    fun applyPreset(preset: SystemPromptPreset) {
        _uiState.update { it.copy(systemPrompt = preset.prompt) }
    }

    fun toggleSystemPromptExpanded() {
        _uiState.update { it.copy(isSystemPromptExpanded = !it.isSystemPromptExpanded) }
    }

    fun setThreadCount(threads: Int) {
        _uiState.update { it.copy(threadCount = threads) }
    }

    fun setTemperature(temp: Float) {
        _uiState.update { it.copy(temperature = temp) }
    }

    private data class NativeLoadOutcome(
        val info: LocalModelInfo?,
        val error: String
    )

    private fun availableRamBytes(): Long = try {
        val manager = getApplication<Application>()
            .getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(memoryInfo)
        memoryInfo.availMem.coerceAtLeast(0L)
    } catch (e: Exception) {
        Log.w(TAG, "Не удалось получить available RAM: ${e.message}")
        0L
    }

    private fun loadNativeModel(path: String): NativeLoadOutcome {
        if (!LLMFlags.LOCAL_GGUF_ENABLED) {
            return NativeLoadOutcome(null, "Local model loading is disabled")
        }
        return try {
            val json: String = error("Local model loading is disabled in stage C")
            val info = LocalModelInfo.parse(json)
            if (info != null) {
                val loaded = info.ok && info.modelLoaded && info.nativeResources == 2 &&
                    info.contextSize > 0
                val error = if (loaded) {
                    ""
                } else {
                    info.errorMessage.ifBlank { "Нативный загрузчик вернул некорректный результат" }
                }
                return NativeLoadOutcome(info, error)
            }
            // The compatibility native API returns plain text. Treat an empty or
            // malformed structured response as an error rather than assuming success.
            NativeLoadOutcome(null, json.ifBlank { "Нативный загрузчик вернул пустой ответ" })
        } catch (e: LinkageError) {
            val message = "Нативная GGUF-библиотека недоступна: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, message, e)
            NativeLoadOutcome(null, message)
        } catch (e: Exception) {
            val message = "Ошибка нативной загрузки GGUF: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, message, e)
            NativeLoadOutcome(null, message)
        }
    }

    private fun localReadyMessage(displayName: String, info: LocalModelInfo): String {
        val moe = if (info.isQwen2Moe) {
            " • experts=${info.expertCount} • top-k=${info.topK}"
        } else ""
        return "Модель готова: $displayName • ${info.architecture} • context=${info.contextSize}" +
            moe + " • estimate=${formatLocalBytes(info.memoryEstimateBytes)}"
    }

    /**
     * Загрузка модели из URI Android Storage Access Framework (SAF).
     * Приоритет отдается прямому чтению без копирования.
     */
    fun loadModelUri(uri: Uri) {
        if (!LLMFlags.LOCAL_GGUF_ENABLED) {
            _uiState.update { it.copy(statusMessage = "Выберите облачный провайдер") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val contentResolver = getApplication<Application>().contentResolver
            val (displayName, fileSize) = queryUriMetadata(contentResolver, uri)

            _uiState.update {
                it.copy(
                    isLoadingModel = true,
                    statusMessage = "Подготовка файла модели ($displayName)..."
                )
            }

            openPfd?.close()
            openPfd = null

            // Способ 1: Прямой путь к файлу (если схема uri = file)
            if (uri.scheme == "file") {
                val directPath = uri.path
                if (directPath != null && File(directPath).canRead()) {
                    loadModelInternal(directPath, displayName)
                    return@launch
                }
            }

            // Способ 2: Открытие через File Descriptor (SAF proc/self/fd)
            try {
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val fd = pfd.fd
                    val fdPath = "/proc/self/fd/$fd"

                    val realPath = try {
                        android.system.Os.readlink(fdPath)
                    } catch (_: Exception) {
                        null
                    }

                    val pathToUse = if (realPath != null && File(realPath).canRead() && File(realPath).length() > 0) {
                        Log.i(TAG, "Определен прямой путь к файлу: $realPath")
                        pfd.close()
                        realPath
                    } else {
                        Log.i(TAG, "Используем дескриптор SAF: $fdPath")
                        openPfd = pfd
                        fdPath
                    }

                    _uiState.update {
                        it.copy(statusMessage = "Загрузка модели в память ($displayName)...")
                    }

                    val outcome = loadNativeModel(pathToUse)
                    val info = outcome.info
                    if (outcome.error.isEmpty() && info?.modelLoaded == true) {
                        Unit
                        val direct = if (File(pathToUse).exists() && File(pathToUse).length() > 0) pathToUse else null
                        saveLastModelInfo(direct, uri.toString(), displayName)
                        _uiState.update {
                            it.copy(
                                isModelLoaded = true,
                                isLoadingModel = false,
                                modelPath = displayName,
                                localModelInfo = info,
                                localModelErrorCode = "",
                                statusMessage = if (info.isQwen2Moe) {
                                    localReadyMessage(displayName, info)
                                } else {
                                    "Модель готова: $displayName"
                                }
                            )
                        }
                        updateRamUsage()
                        return@launch
                    } else {
                        Log.w(TAG, "Не удалось загрузить напрямую ($pathToUse): ${outcome.error}")
                        val errorCode = info?.errorCode.orEmpty()
                        // Preserve the legacy dense fallback. A file-verified
                        // MoE may retry only an open/descriptor failure; validation,
                        // admission, cancellation, and load failures are fatal.
                        val isMoe = info?.isQwen2Moe == true
                        val legacyFatal = outcome.error.contains("unknown model architecture") ||
                            outcome.error.contains("unsupported") ||
                            outcome.error.contains("нехватка памяти") ||
                            outcome.error.contains("out of memory") ||
                            outcome.error.contains("cannot allocate")
                        val canRetryFromCache = errorCode == "E_GGUF_OPEN" ||
                            (!isMoe && !legacyFatal)
                        if (!canRetryFromCache) {
                            openPfd?.close()
                            openPfd = null
                            Unit
                            _uiState.update {
                                it.copy(
                                    isModelLoaded = false,
                                    isLoadingModel = false,
                                    localModelInfo = info,
                                    localModelErrorCode = errorCode,
                                    statusMessage = formatLoadError(outcome.error, if (info?.isQwen2Moe == true) errorCode else "")
                                )
                            }
                            updateRamUsage()
                            return@launch
                        }
                        openPfd?.close()
                        openPfd = null
                        _uiState.update {
                            it.copy(
                                localModelInfo = null,
                                localModelErrorCode = "",
                                statusMessage = "Прямой доступ не удался. Проверка места для локального кэша..."
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Ошибка открытия FileDescriptor: ${e.message}")
            }

            // Способ 3: Кэширование во внутреннее хранилище приложения при необходимости
            val appFilesDir = getApplication<Application>().filesDir
            val freeBytes = appFilesDir.freeSpace
            val neededBytes = if (fileSize > 0) fileSize else 1500L * 1024 * 1024

            if (freeBytes < neededBytes + 150L * 1024 * 1024) {
                val freeMb = freeBytes / (1024 * 1024)
                val needMb = neededBytes / (1024 * 1024)
                _uiState.update {
                    it.copy(
                        isModelLoaded = false,
                        isLoadingModel = false,
                        statusMessage = "Прямой доступ отклонен ОС. Для кэша свободно $freeMb МБ, нужно $needMb МБ."
                    )
                }
                return@launch
            }

            val modelsDir = File(appFilesDir, "models").apply { mkdirs() }
            val cacheFile = File(modelsDir, displayName.ifBlank { "model.gguf" })
            try {
                _uiState.update {
                    it.copy(statusMessage = "Копирование модели в папку models...")
                }

                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(cacheFile).use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        var bytesCopied = 0L
                        var lastReportTime = System.currentTimeMillis()

                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            output.write(buffer, 0, read)
                            bytesCopied += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportTime > 600) {
                                lastReportTime = now
                                val progress = if (fileSize > 0) " (${(bytesCopied * 100 / fileSize)}%)" else ""
                                _uiState.update {
                                    it.copy(statusMessage = "Копирование во внутренний кэш$progress...")
                                }
                            }
                        }
                    }
                }

                loadModelInternal(cacheFile.absolutePath, displayName)

            } catch (e: Exception) {
                if (cacheFile.exists()) cacheFile.delete()
                _uiState.update {
                    it.copy(
                        isModelLoaded = false,
                        isLoadingModel = false,
                        statusMessage = "Ошибка кэширования модели: ${e.message}"
                    )
                }
            }
        }
    }

    private fun loadModelInternal(path: String, displayName: String) {
        if (!LLMFlags.LOCAL_GGUF_ENABLED) return
        _uiState.update {
            it.copy(
                isLoadingModel = true,
                statusMessage = "Инициализация llama.cpp ($displayName)..."
            )
        }
        updateRamUsage()

        val outcome = loadNativeModel(path)
        val info = outcome.info
        if (outcome.error.isEmpty() && info?.modelLoaded == true) {
            Unit
            saveLastModelInfo(path, null, displayName)
            _uiState.update {
                it.copy(
                    isModelLoaded = true,
                    isLoadingModel = false,
                    modelPath = displayName,
                    localModelInfo = info,
                    localModelErrorCode = "",
                    statusMessage = if (info.isQwen2Moe) {
                        localReadyMessage(displayName, info)
                    } else {
                        "Модель готова: $displayName"
                    }
                )
            }
        } else {
            val errorCode = info?.errorCode.orEmpty()
            Unit
            _uiState.update {
                it.copy(
                    isModelLoaded = false,
                    isLoadingModel = false,
                    localModelInfo = info,
                    localModelErrorCode = errorCode,
                    statusMessage = formatLoadError(outcome.error, if (info?.isQwen2Moe == true) errorCode else "")
                )
            }
        }
        updateRamUsage()
    }

    private fun formatLoadError(error: String, errorCode: String = ""): String {
        return when (errorCode) {
            "E_CANCELLED" -> "Загрузка модели отменена"
            "E_MEMORY_UNKNOWN" -> "Не удалось определить доступную RAM. Загрузка qwen2moe заблокирована."
            "E_MEMORY_INSUFFICIENT" -> "Недостаточно RAM для модели и KV-кэша. Выберите меньшую модель или закройте тяжелые приложения."
            "E_MEMORY_ESTIMATE_OVERFLOW" -> "Некорректные размеры модели: оценка памяти переполняет вычисления."
            "E_CONTEXT_CREATE" -> "Не удалось создать контекст модели после проверки памяти."
            "E_MODEL_LOAD" -> "Не удалось загрузить веса GGUF: $error"
            "E_GGUF_OPEN" -> "Не удалось открыть файл модели: $error"
            "E_MMAP_UNSUPPORTED" -> "Для qwen2moe требуется mmap. Неподдерживаемый fallback в RAM отключён."
            "E_TOP_K_INVALID" -> "Некорректные expert_count/top_k в GGUF. Значения не подставляются по умолчанию."
            "E_ARCH_UNSUPPORTED" -> "Архитектура не поддерживается этим MVP. Поддерживается только file-verified qwen2moe для MoE."
            "E_METADATA_MISSING", "E_METADATA_TYPE", "E_METADATA_VALUE",
            "E_TENSOR_MISSING", "E_TENSOR_TYPE", "E_TENSOR_SHAPE", "E_TENSOR_UNEXPECTED",
            "E_GGUF_INVALID", "E_GGUF_TRUNCATED", "E_GGUF_UNSUPPORTED", "E_GGUF_SHARDED" ->
                "Некорректный или неподдерживаемый GGUF ($errorCode): $error"
            else -> when {
                error.contains("unknown model architecture: 'qwen35'") || error.contains("'qwen35'") ->
                    "Архитектура 'qwen35' (Qwen 3.5) содержит гибридные слои DeltaNet и не поддерживается мобильным llama.cpp. Используйте официальные модели линейки Qwen 2.5 (архитектура 'qwen2') или Llama-3.2."
                error.contains("unknown model architecture") ->
                    "Неподдерживаемая архитектура ($error). Поддерживаются архитектуры: Qwen 2.5 (qwen2), LLaMA 3/3.2 (llama), Gemma 2 (gemma2), Mistral, Phi-3."
                error.contains("недостаточно памяти") || error.contains("out of memory") ->
                    "Недостаточно RAM для модели. Выберите модель 1.5B или закройте тяжелые приложения."
                else -> error
            }
        }
    }

    fun loadModel(filePath: String) {
        if (!LLMFlags.LOCAL_GGUF_ENABLED) {
            _uiState.update { it.copy(statusMessage = "Выберите облачный провайдер") }
            return
        }
        val fileName = File(filePath).name
        // A direct path does not need the descriptor used by a previous SAF
        // load. Keep that descriptor only while native code is using its
        // /proc/self/fd path.
        openPfd?.close()
        openPfd = null
        viewModelScope.launch(Dispatchers.IO) {
            loadModelInternal(filePath, fileName)
        }
    }

    private fun queryUriMetadata(contentResolver: ContentResolver, uri: Uri): Pair<String, Long> {
        var name = "model.gguf"
        var size = 0L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIndex != -1) cursor.getString(nameIndex)?.let { name = it }
                    if (sizeIndex != -1) size = cursor.getLong(sizeIndex)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ошибка чтения метаданных: ${e.message}")
        }
        return Pair(name, size)
    }

    /**
     * Отправка сообщения в чат с сохранением многошаговой истории диалога (Multi-turn chat).
     * Если модель уже генерирует ответ — безопасно ставит дополнение в очередь (`enqueueFollowUp`),
     * не перебивая текущее сообщение.
     */
    // ==================== Фоновый веб-чат DeepSeek (без прыжков между окнами) ====================

    /**
     * Отправляет сообщение в невидимый WebView DeepSeek и возвращает ответ
     * в обычную ленту чата. Полноэкранный сайт при этом не открывается.
     */
    private fun startHiddenWebExchange(prompt: String, snapshot: UiState) {
        val userMessage = ChatMessage(role = MessageRole.USER, text = prompt)
        val assistantMessage = ChatMessage(role = MessageRole.ASSISTANT, text = "", isStreaming = true)
        val assistantId = assistantMessage.id
        val chatIdSnapshot = snapshot.currentChatId
        val toolLoopOn = snapshot.deepSeekToolLoopEnabled &&
            snapshot.executionMode == AgentExecutionMode.BUILD
        val enabledTools = snapshot.deepSeekEnabledTools
        val systemPrefix = buildDeepSeekSystemPrefix(
            skillsEnabled = snapshot.deepSeekSkillsEnabled,
            skills = snapshot.skills,
            userPrompt = prompt,
            termuxStatus = snapshot.termuxStatus,
            searchEngine = snapshot.browserSearchEngine,
            executionMode = snapshot.executionMode
        )
        // The ordinary WebView path has no system-message channel. In PLAN,
        // prepend the plan-only prefix so the remote model receives the same
        // instruction without enabling the tool loop.
        val exchangePrompt = if (snapshot.executionMode == AgentExecutionMode.PLAN &&
            systemPrefix.isNotBlank()
        ) {
            systemPrefix.trimEnd() + "\n\n" + prompt
        } else {
            prompt
        }

        _uiState.update {
            it.copy(
                messages = it.messages + userMessage + assistantMessage,
                inputText = "",
                attachedDoc = null,
                isGenerating = true,
                pendingToolApproval = null,
                activeToolStatus = if (toolLoopOn) "DeepSeek: цикл с инструментами..." else "DeepSeek: ожидание ответа...",
                statusMessage = ""
            )
        }

        isRemoteCancelled = false
        val myEpoch = generationEpoch.incrementAndGet()

        fun patchAssistant(text: String, streaming: Boolean) {
            _uiState.update { st ->
                st.copy(messages = st.messages.map {
                    if (it.id == assistantId) it.copy(text = text, isStreaming = streaming) else it
                })
            }
        }

        fun fail(reason: String) {
            if (generationEpoch.get() != myEpoch) return
            patchAssistant("⚠️ $reason", false)
            _uiState.update { it.copy(isGenerating = false, activeToolStatus = null, statusMessage = reason) }
        }

        // Фоновый путь не сработал (страница не готова): показываем причину
        // в ленте и открываем полноэкранный сайт для ручного входа.
        fun openWebFallback(reason: String) {
            if (generationEpoch.get() != myEpoch) return
            patchAssistant("⚠️ $reason", false)
            _uiState.update {
                it.copy(
                    isGenerating = false,
                    activeToolStatus = null,
                    statusMessage = reason,
                    isDeepSeekWebVisible = true,
                    isBrowserVisible = false,
                    deepSeekWebSeedPrompt = prompt.trim()
                )
            }
        }

        generationJob = viewModelScope.launch(Dispatchers.IO) {
            val chatId = chatIdSnapshot.ifBlank {
                val newId = UUID.randomUUID().toString()
                dbHelper.createSession(newId, prompt.replace("\n", " ").take(40))
                _uiState.update { it.copy(currentChatId = newId) }
                newId
            }
            runCatching { dbHelper.saveMessage(chatId, userMessage) }
            runCatching {
                val sessions = dbHelper.getAllSessions()
                _uiState.update { it.copy(chatSessions = sessions) }
            }

            val pair = DeepSeekWebBridge.awaitReady(timeoutMs = 40_000L)
            if (pair == null) {
                openWebFallback("Фоновый веб-чат DeepSeek не готов — нужно один раз войти в аккаунт.")
                return@launch
            }
            val (web, controller) = pair

            // После возврата из полноэкранного экрана страница грузится заново,
            // поэтому окно ожидания расширено: иначе форма ещё пуста и отправка падает.
            if (!DeepSeekWebBridge.awaitInputReady(web, controller, timeoutMs = 45_000L)) {
                openWebFallback("Поле ввода DeepSeek не появилось — проверьте VPN и войдите в аккаунт.")
                return@launch
            }

            if (toolLoopOn) {
                val outcome = runCatching {
                    controller.runToolLoop(
                        web = web,
                        userPrompt = prompt,
                        policy = DeepSeekWebController.ToolPolicy(
                            enabledTools = enabledTools,
                            executionMode = snapshot.executionMode
                        ),
                        systemPrefix = systemPrefix,
                        isCancelled = {
                            isRemoteCancelled || _uiState.value.executionMode == AgentExecutionMode.PLAN
                        },
                        onStatus = { s -> _uiState.update { it.copy(activeToolStatus = s) } },
                        onPartial = { p -> patchAssistant(p, true) }
                    )
                }.getOrNull()
                if (outcome == null || outcome.failed) {
                    fail(outcome?.failReason ?: "Сбой цикла инструментов в веб-чате")
                    return@launch
                }
                val text = outcome.finalText.trim()
                if (text.isEmpty()) {
                    fail("DeepSeek вернул пустой ответ")
                    return@launch
                }
                patchAssistant(text, false)
                _uiState.update { it.copy(isGenerating = false, activeToolStatus = null, statusMessage = "") }
                runCatching { dbHelper.saveMessage(chatId, assistantMessage.copy(text = text, isStreaming = false)) }
                return@launch
            }

            // Проверяем не только клик, но и факт отправки: иначе форма могла
            // молча не уйти, и пользователь видел вечное ожидание ответа.
            // Запоминаем текст последнего ответа ДО отправки: иначе старый ответ
            // с прошлого запроса принимался за новый, и чат «висел» в ожидании.
            val baseline = runCatching { controller.readLastAnswer(web) }.getOrNull()
            val sendReport = controller.sendMessageChecked(web, exchangePrompt)
            if (!sendReport.ok) {
                fail(sendReport.reason.ifBlank { "Не удалось отправить сообщение в веб-чат DeepSeek" })
                return@launch
            }
            val answer = controller.waitForAnswer(web, baseline, onProgress = { p -> patchAssistant(p, true) }, sentPrompt = exchangePrompt)
            val text = answer?.trim().orEmpty()
            if (text.isEmpty()) {
                fail("Не удалось прочитать ответ DeepSeek за отведённое время. Ответ мог прийти — откройте веб-чат кнопкой «🌐» и проверьте.")
                return@launch
            }
            patchAssistant(text, false)
            _uiState.update { it.copy(isGenerating = false, activeToolStatus = null, statusMessage = "") }
            runCatching { dbHelper.saveMessage(chatId, assistantMessage.copy(text = text, isStreaming = false)) }
        }
    }

    fun sendMessage(
        userText: String = _uiState.value.inputText,
        explicitAttachment: AttachedDoc? = null,
        useCurrentUiAttachment: Boolean = true
    ) {
        val stateSnapshot = _uiState.value
        if (!stateSnapshot.providerSelected || stateSnapshot.providerType == LLMProviderType.LOCAL_GGUF) {
            _uiState.update {
                it.copy(
                    statusMessage = "Выберите облачный провайдер",
                    isProviderDialogVisible = true
                )
            }
            return
        }
        if (stateSnapshot.isGenerating) {
            if (useCurrentUiAttachment) {
                enqueueFollowUp(userText)
            }
            return
        }

        val attachedList: List<AttachedDoc> = explicitAttachment?.let { listOf(it) }
            ?: if (useCurrentUiAttachment) {
                if (stateSnapshot.attachedDocs.isNotEmpty()) stateSnapshot.attachedDocs
                else listOfNotNull(stateSnapshot.attachedDoc)
            } else emptyList()
        val attached = attachedList.firstOrNull()
        val rawPrompt = userText.trim()
        if (rawPrompt.isEmpty() && attachedList.isEmpty()) return

        val prompt = rawPrompt.ifEmpty {
            when (attached?.category) {
                AttachmentCategory.IMAGE -> "Опиши и проанализируй это изображение (${attached.name})"
                AttachmentCategory.PDF -> "Проанализируй прикреплённый PDF-документ (${attached.name})"
                else -> "Проанализируй прикреплённый файл (${attached?.name ?: "документ"})"
            }
        }

        // Веб-провайдер без API-ключа.
        // Основной путь: фоновый WebView привязан и пользователь вошёл в аккаунт -
        // сообщение уходит туда программно, ответ возвращается в обычную ленту чата.
        // Полноэкранный веб-чат открывается только когда нужен ручной вход.
        if (stateSnapshot.providerType == LLMProviderType.DEEPSEEK_WEB) {
            if (DeepSeekWebBridge.isBound()) {
                startHiddenWebExchange(prompt, stateSnapshot)
            } else {
                _uiState.update {
                    it.copy(
                        isDeepSeekWebVisible = true,
                        isBrowserVisible = false,
                        deepSeekWebSeedPrompt = prompt.trim(),
                        inputText = ""
                    )
                }
            }
            return
        }

        // Готовность определяет ModelClientFactory (фичефлаг локального GGUF,
        // Base URL, API-ключ); внутри логики шагов провайдер не проверяется.
        when (ModelClientFactory.readiness(
            provider = stateSnapshot.providerType,
            isModelLoaded = false,
            customBaseUrl = stateSnapshot.customBaseUrl,
            hasCurrentApiKey = stateSnapshot.hasCurrentApiKey
        )) {
            ModelReadiness.Ready -> Unit
            ModelReadiness.LocalDisabled -> {
                _uiState.update {
                    it.copy(
                        statusMessage = "Выберите облачный провайдер",
                        isProviderDialogVisible = true
                    )
                }
                return
            }
            ModelReadiness.MissingBaseUrl -> {
                _uiState.update {
                    it.copy(
                        statusMessage = "Укажите Base URL для своего OpenAI API",
                        isProviderDialogVisible = true
                    )
                }
                return
            }
            ModelReadiness.MissingApiKey -> {
                _uiState.update {
                    it.copy(
                        statusMessage = "Укажите API-ключ для ${stateSnapshot.providerType.displayName}",
                        isProviderDialogVisible = true
                    )
                }
                return
            }
        }

        val displayUserText = if (attachedList.isNotEmpty()) {
            val names = attachedList.joinToString(", ") { d ->
                val badge = d.summaryBadge.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                "${d.category.emoji} ${d.name}$badge"
            }
            "$names\n$prompt"
        } else {
            prompt
        }

        val userMessage = ChatMessage(
            role = MessageRole.USER,
            text = displayUserText
        )
        val assistantMessage = ChatMessage(
            role = MessageRole.ASSISTANT,
            text = "",
            isStreaming = true
        )

        val previousMessages = stateSnapshot.messages
        val updatedMessages = previousMessages + userMessage + assistantMessage
        val assistantMsgId = assistantMessage.id
        val existingChatId = stateSnapshot.currentChatId
        val activeProvider = stateSnapshot.providerType
        // Stage C has no local transport; keep every agent/cloud branch on the
        // cloud path even if an old in-memory state is supplied by a test.
        val isLocalGguf = false
        val activeCustomBaseUrl = stateSnapshot.customBaseUrl
        val activeRemoteModel = stateSnapshot.openCodeSelectedModel
        val activeTemperature = CLOUD_TEMPERATURE
        val activeTopP = CLOUD_TOP_P
        val baseSysPrompt = stateSnapshot.systemPrompt.trim()
        val agentEnabled = stateSnapshot.agentModeEnabled
        val activeExecutionMode = stateSnapshot.executionMode
        val activeConfirmMode = stateSnapshot.agentConfirmationMode
        val activeThinkingEnabled = stateSnapshot.thinkingEnabled
        val activeSkillsSnapshot = stateSnapshot.skills

        _uiState.update {
            it.copy(
                inputText = if (useCurrentUiAttachment) "" else it.inputText,
                attachedDoc = if (useCurrentUiAttachment) null else it.attachedDoc,
                attachedDocs = if (useCurrentUiAttachment) emptyList() else it.attachedDocs,
                messages = updatedMessages,
                isGenerating = true,
                pendingToolApproval = null,
                activeToolStatus = null,
                statusMessage = "Генерация ответа...",
                tokensPerSecond = 0.0f,
                totalTokensGenerated = 0
            )
        }

        isRemoteCancelled = false
        isLocalCancelled = false
        val myEpoch = generationEpoch.incrementAndGet()
        fun isActiveEpoch(): Boolean = generationEpoch.get() == myEpoch

        // Вся работа с БД, расшифровкой ключа, файлами, телеметрией, Termux и сетью/инференсом — в фоновом потоке
        generationJob = viewModelScope.launch(Dispatchers.IO) {
            if (!isActiveEpoch()) return@launch

            val activeApiKey = SecureKeyStore.getKey(getApplication(), activeProvider)

            val currentChatId = existingChatId.ifBlank {
                val newId = UUID.randomUUID().toString()
                dbHelper.createSession(newId, "Новый чат")
                if (isActiveEpoch()) {
                    _uiState.update { it.copy(currentChatId = newId) }
                }
                newId
            }

            // The provider catalog is the source of the model context budget.
            // This is a background request and is skipped for local/web transports.
            if (agentEnabled && activeProvider != LLMProviderType.LOCAL_GGUF &&
                activeProvider != LLMProviderType.DEEPSEEK_WEB
            ) {
                OpenCodeClient.ensureContextWindow(
                    provider = activeProvider,
                    apiKey = activeApiKey,
                    model = activeRemoteModel,
                    customBaseUrl = activeCustomBaseUrl
                )
            }

            // Единый транспорт: дальше в sendMessage провайдер не проверяется —
            // поведение берётся из modelClient.capabilities.
            val modelClient: ModelClient = ModelClientFactory.create(
                provider = activeProvider,
                apiKey = activeApiKey,
                model = activeRemoteModel,
                temperature = activeTemperature,
                topP = activeTopP,
                customBaseUrl = activeCustomBaseUrl,
                thinkingEnabled = activeThinkingEnabled,
                conversationId = currentChatId
            )

            // V2 applies only to the main cloud agent run. SubagentRunner builds
            // its own config and deliberately leaves openCodeLimits null.
            val openCodeLimits = if (agentEnabled && !modelClient.capabilities.isLocal) {
                OpenCodeLimits.DEFAULT
            } else {
                null
            }

            // Сохраняем сообщение пользователя в БД
            dbHelper.saveMessage(currentChatId, userMessage)

            // Обновляем заголовок чата, если он еще стандартный
            val currentSession = _uiState.value.chatSessions.find { it.id == currentChatId }
            if (currentSession == null || currentSession.title == "Новый чат") {
                val titleSeed = prompt.replace("\n", " ").trim()
                val newTitle = titleSeed.take(30) + if (titleSeed.length > 30) "..." else ""
                dbHelper.updateSessionTitle(currentChatId, newTitle)
                val updatedSessions = dbHelper.getAllSessions()
                if (isActiveEpoch()) {
                    _uiState.update { it.copy(chatSessions = updatedSessions) }
                }
            }

            // A checkpoint is valid only for the assistant message that produced
            // it. This prevents an old compaction from being reused after rollback.
            val restoredCompaction = if (openCodeLimits != null) {
                compactionCheckpointStore.load(
                    chatId = currentChatId,
                    sourceMessageId = previousMessages.lastOrNull()?.id.orEmpty(),
                )
            } else {
                null
            }

            // Keep the full transcript until Compactor can summarize the old
            // part and retain a token-bounded tail. Dropping it here without a
            // summary would cause the very context loss this policy is meant to
            // prevent. Local GGUF retains its existing historyLimit behavior.
            val historyForPrompt = when {
                restoredCompaction != null -> emptyList<ChatMessage>()
                openCodeLimits != null -> previousMessages
                else -> previousMessages.takeLast(modelClient.capabilities.historyLimit)
            }
            val initialHistory = mutableListOf<ApiChatMessage>()

            // 1. Системный промпт + активные скиллы + телеметрия устройства + инструкции агента + директива размышлений
            val resolvedSkills = SkillManager.resolveSkillsForPrompt(
                allSkills = activeSkillsSnapshot,
                userPrompt = prompt,
                isLocalCompact = modelClient.capabilities.compactSkills,
                // Local ordinary chat stays clean; explicit local agent mode and
                // every cloud provider retain the existing automatic skills.
                includeEnabledSkills = !isLocalGguf || agentEnabled
            )
            val effectiveUserPromptText = resolvedSkills.cleanedPrompt

            val telemetryContext = if (DeviceTools.isDeviceQuery(effectiveUserPromptText)) {
                try {
                    DeviceTools.buildTelemetryContext(getApplication())
                } catch (e: Exception) {
                    Log.w(TAG, "Ошибка сбора телеметрии: ${e.message}")
                    ""
                }
            } else {
                ""
            }

            val initialTodos = if (agentEnabled) dbHelper.getTodos(currentChatId) else emptyList()
            // PLAN gets only the explicit planning directive below; never add the
            // BUILD tool schema or its tool-calling instructions to the prompt.
            val agentPrompt = if (agentEnabled && activeExecutionMode == AgentExecutionMode.BUILD) {
                val tStatus = TermuxBridge.checkStatus(getApplication())
                if (isActiveEpoch()) {
                    _uiState.update { it.copy(termuxStatus = tStatus) }
                }
                AgentTools.buildAgentSystemPrompt(
                    termuxStatus = tStatus,
                    searchEngine = stateSnapshot.browserSearchEngine,
                    todos = initialTodos,
                    executionMode = activeExecutionMode
                )
            } else {
                ""
            }

            // Use saved discovery results only: don't block every chat turn on network/Termux MCP handshakes.
            val availableMcpTools = if (agentEnabled && activeExecutionMode == AgentExecutionMode.BUILD) {
                McpManager.getCachedTools(getApplication())
            } else emptyList()

            val mcpPrompt = McpManager.promptForTools(availableMcpTools)

            val thinkingDirective = if (!activeThinkingEnabled) {
                "Режим размышления отключён пользователем. Отвечай сразу по существу без промежуточных рассуждений и без блоков <think>. /no_think"
            } else {
                ""
            }

            val effectiveSysPrompt = listOf(
                baseSysPrompt,
                resolvedSkills.systemBlock,
                telemetryContext,
                agentPrompt,
                mcpPrompt,
                if (isLocalGguf && !agentEnabled) "" else if (activeExecutionMode == AgentExecutionMode.PLAN) "РЕЖИМ ПЛАНА (READ-ONLY): ничего не изменяй и не выполняй действия. Не вызывай инструменты и не открывай/редактируй файлы или сайты. Только проанализируй задачу и выдай пошаговый план, риски и ожидаемые результаты. Выполнение возможно только после явного переключения пользователя в режим BUILD." else "РЕЖИМ BUILD: пользователь разрешил выполнять действия согласно настройкам агента и запрашивать предусмотренные подтверждения.",
                thinkingDirective
            )
                .filter { it.isNotBlank() }
                .joinToString("\n\n")

            if (restoredCompaction != null) {
                // The checkpoint already contains the compacted prefix and its
                // retained tail. Refresh only the system instructions, not the
                // visible chat messages.
                initialHistory.addAll(
                    Compactor.restoreHistory(restoredCompaction, effectiveSysPrompt),
                )
            } else {
                if (effectiveSysPrompt.isNotBlank()) {
                    initialHistory.add(ApiChatMessage("system", effectiveSysPrompt))
                }

                // 2. История предыдущих реплик (очищаем <think> и <agent_steps*> для экономии контекста и совместимости с DeepSeek R1 / Qwen3)
                for (msg in historyForPrompt) {
                    if (msg.role == MessageRole.USER) {
                        initialHistory.add(ApiChatMessage("user", msg.text))
                    } else if (msg.role == MessageRole.ASSISTANT && msg.text.isNotBlank()) {
                        val parsed = ThoughtParser.parse(msg.text, isStreaming = false)
                        val cleanText = if (openCodeLimits != null) {
                            OpenCodeLimits.historyContent(parsed.answerText, parsed.agentSteps)
                        } else {
                            parsed.answerText.trim()
                        }
                        if (cleanText.isNotBlank()) {
                            initialHistory.add(ApiChatMessage("assistant", cleanText))
                        }
                    }
                }
            }

            // 3. Текущее сообщение пользователя с проверкой вложений и локальных файлов (любых форматов)
            val currentImageDataUrls = mutableListOf<String>()
            val filePrefix = if (attachedList.isNotEmpty()) {
                val sb = StringBuilder()
                for (doc in attachedList) {
                    if (doc.imageBase64 != null) {
                        currentImageDataUrls.add("data:image/jpeg;base64,${doc.imageBase64}")
                    }
                    val sizeLabel = UniversalFileParser.formatSize(doc.sizeBytes)
                    if (doc.category == AttachmentCategory.TEXT) {
                        val ext = doc.name.substringAfterLast('.', "").lowercase()
                        sb.append("[Прикреплённый файл: ${doc.name} ($sizeLabel)]:\n```$ext\n${doc.content}\n```\n\n")
                    } else {
                        sb.append("[Прикреплённый файл: ${doc.name} ($sizeLabel, ${doc.mimeType})]:\n${doc.content}\n\n")
                    }
                }
                sb.toString()
            } else ""

            val (enrichedPrompt, loadedLocalFiles, localImages) =
                FileStorageManager.enrichPromptWithLocalFilesAndImages(getApplication(), effectiveUserPromptText)
            currentImageDataUrls.addAll(localImages)
            val finalUserPromptForModel = filePrefix + enrichedPrompt

            initialHistory.add(
                ApiChatMessage(
                    role = "user",
                    content = finalUserPromptForModel,
                    imageDataUrls = currentImageDataUrls
                )
            )

            val cap = modelClient.capabilities
            val maxSteps = when {
                !agentEnabled -> 1
                openCodeLimits != null -> openCodeLimits.steps ?: Int.MAX_VALUE
                else -> AgentStepLimit.forContext(cap.contextWindowTokens, cap.reservedOutputTokens)
            }
            val session = AgentSession()
            session.initTodos(initialTodos)
            val isCancelledCheck: () -> Boolean =
                { isRemoteCancelled || isLocalCancelled || !isActiveEpoch() }
            val config = AgentEngineConfig(
                maxSteps = maxSteps,
                agentEnabled = agentEnabled,
                executionMode = activeExecutionMode,
                supportsNativeToolCalls = cap.supportsNativeToolCalls,
                supportsLengthContinuation = cap.supportsLengthContinuation,
                summarizeOnStepLimit = cap.summarizeOnStepLimit,
                observationMaxChars = cap.observationMaxChars,
                supportsVision = cap.supportsVision,
                malformedAnswerPreviewChars = cap.malformedAnswerPreviewChars,
                notifyObservationStep = cap.notifyObservationStep,
                malformedStatus = cap.recovery.malformedStatus,
                blankStatus = cap.recovery.blankStatus,
                malformedPrompt = cap.recovery.malformed,
                blankPrompt = cap.recovery.blank,
                lengthContinuationPrompt = cap.recovery.lengthContinuationPrompt,
                observationSuffix = cap.recovery.observationSuffix,
                stepLimitPrompt = cap.recovery.stepLimitPrompt,
                maxTokens = if (agentEnabled && openCodeLimits == null) {
                    cap.maxRunTokens
                } else {
                    // OpenCode limits each model request, not the whole run.
                    Int.MAX_VALUE
                },
                maxConsecutiveIdenticalCalls = MAX_CONSECUTIVE_IDENTICAL_CALLS,
                toolTimeoutMs = AGENT_TOOL_TIMEOUT_MS,
                openCodeLimits = openCodeLimits,
            )
            val sink = object : AgentEventSink {
                override fun onLiveText(
                    displayText: String,
                    totalTokens: Int,
                    elapsedSeconds: Float,
                    tokensPerSecond: Float
                ) {
                    _uiState.update { current ->
                        val msgs = current.messages.map { m ->
                            if (m.id == assistantMsgId) {
                                m.copy(text = displayText, tokensPerSec = tokensPerSecond, isStreaming = true)
                            } else {
                                m
                            }
                        }
                        current.copy(
                            messages = msgs,
                            totalTokensGenerated = totalTokens,
                            tokensPerSecond = tokensPerSecond,
                            generationTimeSeconds = elapsedSeconds
                        )
                    }
                }

                override fun onStatus(message: String) {
                    _uiState.update { it.copy(statusMessage = message) }
                }
            }
            val toolExecutor = object : AgentToolExecutor {
                // Approval wait is interactive; actual tool calls have their own timeout below.
                override val timeoutIncludesApproval: Boolean get() = false

                override suspend fun executeBatch(
                    calls: List<AgentToolCall>,
                    reasoningText: String,
                    isCancelled: () -> Boolean,
                    modelStep: Int,
                    tokens: Int?
                ): AgentToolBatchResult {
                    return executeAgentToolCalls(
                        session = session,
                        chatId = currentChatId,
                        modelClient = modelClient,
                        skills = activeSkillsSnapshot,
                        calls = calls,
                        confirmMode = activeConfirmMode,
                        assistantMsgId = assistantMsgId,
                        reasoningText = reasoningText,
                        isCancelled = isCancelled,
                        toolTimeoutMs = config.toolTimeoutMs,
                        modelStep = modelStep,
                        tokens = tokens,
                        outputMaxChars = if (config.openCodeLimits != null) Int.MAX_VALUE else null,
                        openCodeLimits = config.openCodeLimits,
                    )
                }
            }

            try {
                val result = AgentEngine.run(
                    session = session,
                    initialHistory = initialHistory,
                    modelClient = modelClient,
                    toolExecutor = toolExecutor,
                    config = config,
                    isCancelled = isCancelledCheck,
                    sink = sink
                )
                if (!isActiveEpoch()) return@launch

                val generationSeconds = result.generationTimeSeconds
                val finalSpeed = if (generationSeconds > 0.05f) {
                    result.totalTokens / generationSeconds
                } else {
                    0.0f
                }
                val completedMsg = ChatMessage(
                    id = assistantMsgId,
                    role = MessageRole.ASSISTANT,
                    text = result.finalText,
                    tokensPerSec = finalSpeed,
                    isStreaming = false
                )
                dbHelper.saveMessage(currentChatId, completedMsg)

                // Persist the model-only compacted history as well. Without this,
                // the next turn would reload the full visible transcript and undo
                // compaction. A restored checkpoint is advanced on every turn so
                // its source ID stays aligned with the latest assistant message.
                if (openCodeLimits != null && (result.compactionApplied || restoredCompaction != null)) {
                    val checkpointHistory = session.history().toMutableList()
                    val finalAnswer = ThoughtParser.parse(result.finalText, isStreaming = false).answerText
                    if (finalAnswer.isNotBlank()) {
                        checkpointHistory.add(ApiChatMessage("assistant", finalAnswer))
                    }
                    compactionCheckpointStore.save(
                        chatId = currentChatId,
                        sourceMessageId = assistantMsgId,
                        history = checkpointHistory,
                    )
                }
                val refreshedSessions = dbHelper.getAllSessions()

                val fileNote = if (loadedLocalFiles.isNotEmpty()) " (файлы: ${loadedLocalFiles.joinToString()})" else ""
                val actionsCount = result.steps.count { it.tool != "model" }
                val stepsNote = if (actionsCount > 0) " • действий: $actionsCount" else ""
                val doneStatus = if (result.cancelled) {
                    "Генерация остановлена пользователем"
                } else {
                    val reason = when (result.stopReason) {
                        AgentStopReason.TOKEN_LIMIT -> "Остановлено по лимиту токенов."
                        AgentStopReason.REPEATED_CALL -> "Остановлено: обнаружен повторяющийся вызов инструмента."
                        AgentStopReason.STEP_LIMIT -> "Достигнут лимит шагов агента."
                        null -> "Готово."
                    }
                    val tokenPrefix = if (result.tokensAreApproximate) "~" else ""
                    "$reason Токенов: $tokenPrefix${result.totalTokens} " +
                        "(~${String.format(Locale.US, "%.1f", finalSpeed)} tok/s)$stepsNote$fileNote"
                }

                _uiState.update { current ->
                    val msgs = current.messages.map { m ->
                        if (m.id == assistantMsgId) completedMsg else m
                    }
                    current.copy(
                        messages = msgs,
                        chatSessions = refreshedSessions,
                        isGenerating = false,
                        pendingToolApproval = null,
                        activeToolStatus = null,
                        statusMessage = doneStatus,
                        totalTokensGenerated = result.totalTokens,
                        tokensPerSecond = finalSpeed,
                        generationTimeSeconds = generationSeconds
                    )
                }
                if (modelClient.capabilities.isLocal) updateRamUsage()

                val widgetAnswer = ThoughtParser.parse(result.finalText, isStreaming = false).answerText.ifBlank { result.finalText }
                if (widgetAnswer.isNotBlank()) {
                    LLMWidgetProvider.updateAllWidgets(
                        getApplication(),
                        prompt,
                        widgetAnswer,
                        if (modelClient.capabilities.isLocal) "Провайдер не выбран" else "${activeProvider.displayName} • $activeRemoteModel"
                    )
                }

                if (!result.cancelled && isActiveEpoch()) {
                    dispatchNextQueuedFollowUp(currentChatId)
                }
            } catch (e: Exception) {
                if (!isActiveEpoch()) return@launch
                Log.e(TAG, "Ошибка генерации через ${activeProvider.displayName}: ${e.message}")
                val errText = session.stepsPrefix() +
                    "⚠️ Ошибка API (${activeProvider.displayName}): ${e.message ?: "Сбой соединения"}"
                val errorMsg = ChatMessage(
                    id = assistantMsgId,
                    role = MessageRole.ASSISTANT,
                    text = errText,
                    isStreaming = false
                )
                dbHelper.saveMessage(currentChatId, errorMsg)
                _uiState.update { current ->
                    val msgs = current.messages.map { m ->
                        if (m.id == assistantMsgId) errorMsg else m
                    }
                    current.copy(
                        messages = msgs,
                        isGenerating = false,
                        pendingToolApproval = null,
                        activeToolStatus = null,
                        statusMessage = "Ошибка ${activeProvider.displayName}: ${e.message}"
                    )
                }
            }
        }
    }

    /** Выполняет один инструмент с независимым таймаутом и error result для модели. */
    private suspend fun executeToolWithTimeout(
        call: AgentToolCall,
        chatId: String,
        defaultTimeoutMs: Long,
        delegateHandler: (suspend (AgentToolCall) -> AgentToolResult)? = null,
        outputMaxChars: Int? = null,
    ): AgentToolResult {
        // Defense in depth at the actual execution boundary. The engine already
        // gates PLAN, and this also covers a mode change during an active run.
        if (_uiState.value.executionMode == AgentExecutionMode.PLAN) {
            return AgentToolResult(
                tool = call.tool,
                ok = false,
                summary = "PLAN: инструмент не выполнен",
                output = "Режим PLAN запрещает вызовы инструментов; переключитесь в BUILD для выполнения."
            )
        }
        // Termux уже имеет собственный timeout_sec; не обрезаем его раньше
        // запрошенного моделью времени, а внешний guard ставим с небольшим запасом.
        val timeoutMs = when {
            call.tool == "delegate_task" -> maxOf(defaultTimeoutMs, 60_000L)
            call.tool == "run_termux" && defaultTimeoutMs > 0 -> {
                val termuxTimeoutMs = call.args.optInt("timeout_sec", 35).coerceIn(5, 180) * 1_000L
                maxOf(defaultTimeoutMs, termuxTimeoutMs + 5_000L)
            }
            else -> defaultTimeoutMs
        }

        val executed = try {
            if (timeoutMs > 0) {
                withTimeoutOrNull(timeoutMs) {
                    AgentTools.execute(
                        getApplication(),
                        call,
                        chatId = chatId,
                        delegateHandler = delegateHandler,
                        outputMaxChars = outputMaxChars,
                    )
                }
            } else {
                AgentTools.execute(
                    getApplication(),
                    call,
                    chatId = chatId,
                    delegateHandler = delegateHandler,
                    outputMaxChars = outputMaxChars,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AgentToolResult(
                tool = call.tool,
                ok = false,
                summary = "Ошибка ${call.tool}: ${e.message}",
                output = "Ошибка при выполнении ${call.tool}: ${e.message ?: e.javaClass.simpleName}"
            )
        }

        return executed ?: AgentToolResult(
            tool = call.tool,
            ok = false,
            summary = "Таймаут ${call.tool}",
            output = "Инструмент '${call.tool}' не завершился за ${timeoutMs / 1_000} с. " +
                "Ошибка передана модели как наблюдение; измените команду или уменьшите объём работы."
        )
    }

    /** Expires only app-owned retained output files; chat and tool source files are untouched. */
    private fun cleanupRetainedToolOutputs(directory: File) {
        val cutoff = System.currentTimeMillis() - TOOL_OUTPUT_RETENTION_MS
        directory.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("tool_") && file.name.endsWith(".txt") &&
                file.lastModified() < cutoff
            ) {
                file.delete()
            }
        }
    }

    /** Retains oversized V2 output before replacing the inline value with its bounded excerpt. */
    private fun prepareOpenCodeToolResult(
        result: AgentToolResult,
        limits: OpenCodeLimits,
    ): AgentToolResult {
        val truncated = OpenCodeLimits.truncateToolOutput(
            text = result.output,
            maxLines = limits.toolOutputMaxLines,
            maxBytes = limits.toolOutputMaxBytes,
        )
        if (truncated == result.output) return result

        val outputPath = try {
            val directory = File(getApplication<Application>().filesDir, "tool-output")
            cleanupRetainedToolOutputs(directory)
            if (!directory.isDirectory && !directory.mkdirs()) null
            else {
                val file = File(directory, "tool_${UUID.randomUUID()}.txt")
                file.writeText(result.output)
                file.absolutePath
            }
        } catch (_: Exception) {
            null
        }
        if (outputPath == null) return result.copy(output = truncated)
        return result.copy(
            output = OpenCodeLimits.truncateToolOutput(
                text = result.output,
                maxLines = limits.toolOutputMaxLines,
                maxBytes = limits.toolOutputMaxBytes,
                retentionPath = outputPath,
            ),
            outputPath = outputPath,
        )
    }

    private suspend fun executeAgentToolCalls(
        session: AgentSession,
        chatId: String,
        modelClient: ModelClient,
        skills: List<AgentSkill>,
        calls: List<AgentToolCall>,
        confirmMode: AgentConfirmationMode,
        assistantMsgId: String,
        reasoningText: String,
        isCancelled: () -> Boolean,
        toolTimeoutMs: Long,
        modelStep: Int,
        tokens: Int?,
        outputMaxChars: Int? = null,
        openCodeLimits: OpenCodeLimits? = null,
    ): AgentToolBatchResult {
        val observations = StringBuilder()
        val capturedImages = mutableListOf<String>()
        val delegateHandler: suspend (AgentToolCall) -> AgentToolResult = { call ->
            SubagentRunner.run(
                context = getApplication(),
                modelClient = modelClient,
                task = call.args.optString("task"),
                skillId = call.args.optString("skill_id"),
                contextPreview = call.args.optString("context"),
                skills = skills,
                chatId = chatId,
                isCancelled = {
                    isCancelled() || _uiState.value.executionMode == AgentExecutionMode.PLAN
                }
            )
        }

        try {
            for (call in calls) {
                if (isCancelled()) break
                session.addToolCall(call)

                val argsDisplay = AgentTools.formatArgsForDisplay(call).take(2000)

                if (AgentTools.needsConfirmation(call, confirmMode)) {
                    val approval = AgentTools.buildApprovalPrompt(call)
                    // rawJson содержит разный envelope у native/text parsers; args + tool дают
                    // один identity для одинакового вызова в обоих протоколах.
                    val argsJson = call.args.toString()
                    val hasGrant = (approval.canGrantSession || approval.canGrantFolder) &&
                        permissionGate.isAllowed(
                            chatId = chatId,
                            tool = call.tool,
                            argsJson = argsJson,
                            folderPath = approval.folderPath
                        )

                    if (!hasGrant) {
                        val deferred = CompletableDeferred<ToolApprovalDecision>()
                        pendingApprovalDeferred = deferred
                        _uiState.update {
                            it.copy(
                                pendingToolApproval = approval,
                                activeToolStatus = "⏳ Ожидание подтверждения: ${approval.title}",
                                statusMessage = "Подтвердите действие агента в чате"
                            )
                        }

                        val decision = deferred.await()
                        pendingApprovalDeferred = null
                        _uiState.update { it.copy(pendingToolApproval = null) }

                        val approved = when (decision) {
                            ToolApprovalDecision.APPROVE_ONCE -> true
                            ToolApprovalDecision.APPROVE_SESSION -> {
                                val allowed = approval.canGrantSession && !isCancelled()
                                if (allowed) {
                                    permissionGate.grantSession(chatId, call.tool, argsJson)
                                }
                                allowed
                            }
                            ToolApprovalDecision.APPROVE_FOLDER -> {
                                val allowed = approval.canGrantFolder &&
                                    approval.folderPath.isNotBlank() && !isCancelled()
                                if (allowed) {
                                    permissionGate.grantFolder(chatId, call.tool, approval.folderPath)
                                }
                                allowed
                            }
                            ToolApprovalDecision.DENY -> false
                        }

                        if (!approved || isCancelled()) {
                            val shortTarget = approval.targetDisplay.lineSequence().firstOrNull()?.take(56) ?: ""
                            session.addStep(
                                AgentStepLog(
                                    index = session.steps().size + 1,
                                    tool = call.tool,
                                    status = "denied",
                                    summary = "Отклонено: ${approval.title} ($shortTarget)",
                                    argsPreview = argsDisplay,
                                    output = "Операция отклонена пользователем.",
                                    durationMs = 0L,
                                    reasoning = reasoningText,
                                    tokens = tokens,
                                    modelStep = modelStep,
                                    tokensAreApproximate = session.tokensAreApproximate
                                )
                            )
                            session.addToolResult(
                                AgentToolResult(
                                    tool = call.tool,
                                    ok = false,
                                    summary = "Отклонено: ${approval.title}",
                                    output = "Операция отклонена пользователем."
                                )
                            )
                            updateAssistantStepsPreview(assistantMsgId, session)
                            observations.append("<tool_result tool=\"${call.tool}\" status=\"denied\">\n")
                            observations.append("[Отклонено пользователем] Пользователь запретил выполнять операцию '${approval.title}' для '$shortTarget'.")
                            observations.append("\n</tool_result>\n")
                            continue
                        }
                    }
                }

                val isBrowserTool = call.tool.startsWith("browser_")
                _uiState.update {
                    it.copy(
                        activeToolStatus = if (isBrowserTool) "🌐 Браузер: ${call.tool}..." else "⚙️ Выполняется: ${call.tool}...",
                        statusMessage = if (isBrowserTool) "Агент работает в браузере (${call.tool})..." else "Агент выполняет ${call.tool}..."
                    )
                }

                val t0 = System.currentTimeMillis()
                val rawResult = executeToolWithTimeout(
                    call = call,
                    chatId = chatId,
                    defaultTimeoutMs = toolTimeoutMs,
                    delegateHandler = delegateHandler,
                    outputMaxChars = outputMaxChars,
                )
                val elapsedMs = System.currentTimeMillis() - t0
                val res = openCodeLimits?.let {
                    prepareOpenCodeToolResult(rawResult, it)
                } ?: rawResult
                session.addToolResult(res)
                if (call.tool == "todo_write" && res.ok) {
                    // Следующий модельный шаг и TodoSheet получают один актуальный snapshot.
                    val updatedTodos = dbHelper.getTodos(chatId)
                    session.setTodos(updatedTodos)
                    if (_uiState.value.currentChatId == chatId) {
                        _uiState.update { it.copy(todos = updatedTodos) }
                    }
                }

                if (!res.imageDataUrl.isNullOrBlank()) {
                    capturedImages.add(res.imageDataUrl)
                }

                session.addStep(
                    AgentStepLog(
                        index = session.steps().size + 1,
                        tool = call.tool,
                        status = if (res.ok) "ok" else "error",
                        summary = res.summary,
                        argsPreview = argsDisplay,
                        output = if (openCodeLimits != null) {
                            OpenCodeLimits.utf8Prefix(
                                res.output,
                                openCodeLimits.toolOutputMaxBytes,
                            )
                        } else {
                            res.output.take(4_000)
                        },
                        durationMs = elapsedMs,
                        reasoning = reasoningText,
                        tokens = tokens,
                        modelStep = modelStep,
                        tokensAreApproximate = session.tokensAreApproximate
                    )
                )
                updateAssistantStepsPreview(assistantMsgId, session)

                observations.append("<tool_result tool=\"${call.tool}\" status=\"${if (res.ok) "ok" else "error"}\">\n")
                observations.append(res.output)
                observations.append("\n</tool_result>\n")
            }

            return AgentToolBatchResult(observations.toString().trim(), capturedImages)
        } finally {
            _uiState.update { it.copy(activeToolStatus = null) }
        }
    }

    private fun updateAssistantStepsPreview(assistantMsgId: String, session: AgentSession) {
        val prefix = session.stepsPrefix()
        _uiState.update { current ->
            val msgs = current.messages.map { m ->
                if (m.id == assistantMsgId) m.copy(text = prefix, isStreaming = true) else m
            }
            current.copy(messages = msgs)
        }
    }

    /**
     * Отменяет ранее отправленное сообщение пользователя и откатывает историю чата
     * (как в UI, так и в SQLite) к моменту строго ДО этого сообщения.
     */
    fun rollbackToMessage(messageId: String, restoreToInput: Boolean = true) {
        val state = _uiState.value
        val targetIndex = state.messages.indexOfFirst { it.id == messageId && it.role == MessageRole.USER }
        if (targetIndex == -1) return

        // Мгновенно прерываем любую текущую генерацию, ожидание подтверждения и фоновые команды Termux
        generationEpoch.incrementAndGet()
        generationJob?.cancel()
        generationJob = null
        isRemoteCancelled = true
        isLocalCancelled = true
        pendingApprovalDeferred?.complete(ToolApprovalDecision.DENY)
        pendingApprovalDeferred = null
        TermuxBridge.cancelAllPending()

        val targetMsg = state.messages[targetIndex]
        val removedCount = state.messages.size - targetIndex
        val remaining = state.messages.subList(0, targetIndex)
        val chatId = state.currentChatId
        val restoredPrompt = if (restoreToInput) extractCleanUserPrompt(targetMsg.text) else state.inputText

        if (chatId.isNotBlank()) {
            dbHelper.replaceChatMessages(chatId, remaining)
            compactionCheckpointStore.clear(chatId)
            if (remaining.isEmpty()) {
                dbHelper.updateSessionTitle(chatId, "Новый чат")
            }
        }
        val refreshedSessions = dbHelper.getAllSessions()

        _uiState.update { current ->
            current.copy(
                messages = remaining,
                chatSessions = refreshedSessions,
                inputText = restoredPrompt,
                queuedFollowUps = emptyList(),
                isGenerating = false,
                pendingToolApproval = null,
                activeToolStatus = null,
                statusMessage = "↩️ Чат откачен (удалено сообщений: $removedCount)"
            )
        }
    }

    private fun extractCleanUserPrompt(displayText: String): String {
        val lines = displayText.lines()
        if (lines.size >= 2) {
            val firstLine = lines.first()
            val startsWithAttachmentEmoji = AttachmentCategory.values().any { firstLine.startsWith("${it.emoji} ") }
            if (startsWithAttachmentEmoji) {
                return lines.drop(1).joinToString("\n").trim()
            }
        }
        return displayText.trim()
    }

    fun clearChat() {
        if (_uiState.value.isGenerating) {
            stopGeneration()
        }
        val currentId = _uiState.value.currentChatId
        if (currentId.isNotBlank()) {
            dbHelper.deleteSession(currentId)
            compactionCheckpointStore.clear(currentId)
            dbHelper.createSession(currentId, "Новый чат")
            val refreshed = dbHelper.getAllSessions()
            _uiState.update {
                it.copy(
                    chatSessions = refreshed,
                    messages = emptyList(),
                    todos = emptyList(),
                    queuedFollowUps = emptyList(),
                    statusMessage = if (it.isReadyToChat) "Диалог очищен" else buildIdleStatus(it)
                )
            }
        } else {
            _uiState.update {
                it.copy(
                    messages = emptyList(),
                    todos = emptyList(),
                    queuedFollowUps = emptyList(),
                    statusMessage = if (it.isReadyToChat) "Диалог очищен" else buildIdleStatus(it)
                )
            }
        }
    }

    fun insertNotePrompt(type: String) {
        val query = when (type) {
            "photos" -> "Сколько фото и видео сохранено на моем телефоне?"
            "storage" -> "Сколько свободно памяти на моем телефоне?"
            "battery" -> "Какой текущий уровень заряда аккумулятора и температура?"
            "device" -> "Какие характеристики, модель и параметры у моего телефона?"
            "summary" -> "Сделай краткое структурированное резюме следующего текста:\n\n"
            "tasks" -> "Выдели четкий список задач (Action Items) с чекбоксами [ ] из следующего текста:\n\n"
            "format" -> "Отредактируй и красиво структурируй текст в формате Markdown:\n\n"
            "explain" -> "Объясни простыми словами следующую тему:\n\n"
            else -> ""
        }

        if (type in listOf("photos", "storage", "battery", "device")) {
            if (_uiState.value.inputText.isBlank() && _uiState.value.isReadyToChat && !_uiState.value.isGenerating) {
                sendMessage(query)
            } else {
                _uiState.update { it.copy(inputText = query) }
            }
        } else {
            _uiState.update {
                it.copy(inputText = query + it.inputText)
            }
        }
    }

    fun stopGeneration() {
        generationEpoch.incrementAndGet()
        generationJob?.cancel()
        generationJob = null
        isRemoteCancelled = true
        isLocalCancelled = true
        pendingApprovalDeferred?.complete(ToolApprovalDecision.DENY)
        pendingApprovalDeferred = null
        TermuxBridge.cancelAllPending()

        val currentId = _uiState.value.currentChatId
        _uiState.update { current ->
            val msgs = current.messages.map { m ->
                if (m.isStreaming) {
                    val stopped = m.copy(isStreaming = false)
                    if (currentId.isNotBlank() && stopped.text.isNotBlank()) {
                        dbHelper.saveMessage(currentId, stopped)
                    }
                    stopped
                } else {
                    m
                }
            }
            current.copy(
                messages = msgs,
                isGenerating = false,
                pendingToolApproval = null,
                activeToolStatus = null,
                statusMessage = "Генерация остановлена пользователем"
            )
        }
    }

    fun unloadModel() {
        // Kept for source compatibility. Stage C never calls native unload or
        // changes the saved GGUF preferences.
        if (_uiState.value.isGenerating) stopGeneration()
        _uiState.update {
            it.copy(
                isModelLoaded = false,
                isLoadingModel = false,
                modelPath = "",
                localModelInfo = null,
                localModelErrorCode = "",
                tokensPerSecond = 0.0f,
                allocatedRamMb = 0,
                statusMessage = buildIdleStatus(it)
            )
        }
    }

    private fun updateRamUsage() {
        val rssMb = try {
            File("/proc/self/status").useLines { lines ->
                val line = lines.firstOrNull { it.startsWith("VmRSS:") }
                line?.split("\\s+".toRegex())?.getOrNull(1)?.toLongOrNull()?.div(1024)
            }
        } catch (_: Exception) {
            null
        }

        val fallbackMem = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)
        val finalMb = rssMb ?: fallbackMem
        _uiState.update { it.copy(allocatedRamMb = finalMb) }
    }
}

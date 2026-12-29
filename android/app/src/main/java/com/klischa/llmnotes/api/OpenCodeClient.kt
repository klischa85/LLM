package com.klischa.llmnotes.api

import android.util.Log
import com.klischa.llmnotes.AgentToolCall
import com.klischa.llmnotes.agent.ToolDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Каталог поддерживаемых облачных провайдеров LLM: бесплатные облачные тарифы,
 * ведущие коммерческие API и произвольный OpenAI-совместимый сервер.
 *
 * Имена прежних значений enum (DEEPSEEK, OPENROUTER, GROQ, OPENCODE_ZEN, OPENCODE_GO)
 * сохранены без изменений для обратной совместимости настроек пользователей.
 * Устаревшее значение LOCAL_GGUF больше не поддерживается и мигрируется на облачного провайдера.
 */
enum class LLMProviderType(
    val displayName: String,
    val chipLabel: String,
    val baseUrl: String,
    val apiKeyUrl: String,
    val apiKeyUrlLabel: String,
    val hasFreeTier: Boolean,
    val keyPlaceholder: String,
    val description: String,
    val tip: String,
    val supportsVision: Boolean = true,
    val requiresApiKey: Boolean = true,
    val isAnthropicNative: Boolean = false
) {
    GEMINI(
        displayName = "Google Gemini (Free)",
        chipLabel = "💎 Gemini",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        apiKeyUrl = "https://aistudio.google.com/apikey",
        apiKeyUrlLabel = "aistudio.google.com/apikey",
        hasFreeTier = true,
        keyPlaceholder = "AIza...",
        description = "💎 Google AI Studio: щедрый бесплатный тариф на Gemini 2.5 Flash / 2.5 Pro / 2.0 Flash с поддержкой изображений и длинного контекста.",
        tip = "💡 Бесплатный API-ключ создаётся за 10 секунд в Google AI Studio без привязки банковской карты.",
        supportsVision = true
    ),
    OPENROUTER(
        displayName = "OpenRouter (Free)",
        chipLabel = "🌐 OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        apiKeyUrl = "https://openrouter.ai/keys",
        apiKeyUrlLabel = "openrouter.ai/keys",
        hasFreeTier = true,
        keyPlaceholder = "sk-or-v1-...",
        description = "🌐 OpenRouter: единый шлюз к сотням моделей, включая десятки бесплатных с суффиксом :free (DeepSeek R1, Llama 3.3, Qwen, Gemini, Mistral).",
        tip = "💡 Модели с пометкой Free (:free) полностью бесплатны на OpenRouter без пополнения баланса.",
        supportsVision = true
    ),
    GROQ(
        displayName = "Groq Cloud (Free)",
        chipLabel = "⚡ Groq",
        baseUrl = "https://api.groq.com/openai/v1",
        apiKeyUrl = "https://console.groq.com/keys",
        apiKeyUrlLabel = "console.groq.com/keys",
        hasFreeTier = true,
        keyPlaceholder = "gsk_...",
        description = "⚡ Groq Cloud: сверхбыстрый бесплатный инференс (200–500 tok/s) на Llama 3.3 70B, Llama 4 Scout (Vision), Qwen3 и DeepSeek R1 Distill.",
        tip = "💡 Бесплатный тариф даёт высокие суточные лимиты и мгновенный отклик для агентных задач.",
        supportsVision = true
    ),
    CEREBRAS(
        displayName = "Cerebras (Free)",
        chipLabel = "🧠 Cerebras",
        baseUrl = "https://api.cerebras.ai/v1",
        apiKeyUrl = "https://cloud.cerebras.ai/",
        apiKeyUrlLabel = "cloud.cerebras.ai",
        hasFreeTier = true,
        keyPlaceholder = "csk-...",
        description = "🧠 Cerebras Inference: бесплатный тариф (~1M токенов/день) с рекордной скоростью генерации на Llama 3.3 70B и Qwen3 32B.",
        tip = "💡 Отличный выбор для быстрого многошагового агента и написания кода.",
        supportsVision = false
    ),
    SAMBANOVA(
        displayName = "SambaNova (Free)",
        chipLabel = "🚀 SambaNova",
        baseUrl = "https://api.sambanova.ai/v1",
        apiKeyUrl = "https://cloud.sambanova.ai/apis",
        apiKeyUrlLabel = "cloud.sambanova.ai/apis",
        hasFreeTier = true,
        keyPlaceholder = "...",
        description = "🚀 SambaNova Cloud: быстрый бесплатный доступ к DeepSeek-R1, DeepSeek-V3, Llama 3.3 70B и Qwen2.5-Coder 32B.",
        tip = "💡 Бесплатный API-ключ доступен сразу после регистрации на cloud.sambanova.ai.",
        supportsVision = true
    ),
    GITHUB_MODELS(
        displayName = "GitHub Models (Free)",
        chipLabel = "🐙 GitHub",
        baseUrl = "https://models.inference.ai.azure.com",
        apiKeyUrl = "https://github.com/settings/tokens",
        apiKeyUrlLabel = "github.com/settings/tokens",
        hasFreeTier = true,
        keyPlaceholder = "github_pat_... / ghp_...",
        description = "🐙 GitHub Models: бесплатный доступ по вашему GitHub Token к GPT-4o, GPT-4o-mini, DeepSeek-R1, Llama 3.3 70B и Phi-4.",
        tip = "💡 Создайте Fine-grained PAT с правом models:read (или классический токен) на github.com/settings/tokens.",
        supportsVision = true
    ),
    HUGGINGFACE(
        displayName = "HuggingFace (Free)",
        chipLabel = "🤗 HuggingFace",
        baseUrl = "https://router.huggingface.co/v1",
        apiKeyUrl = "https://huggingface.co/settings/tokens",
        apiKeyUrlLabel = "huggingface.co/settings/tokens",
        hasFreeTier = true,
        keyPlaceholder = "hf_...",
        description = "🤗 HuggingFace Inference Router: бесплатные ежемесячные кредиты на открытые модели Qwen, DeepSeek-R1, Llama 3.3 и Mistral.",
        tip = "💡 Создайте токен с правом «Make calls to Inference Providers» на huggingface.co/settings/tokens.",
        supportsVision = true
    ),
    MISTRAL(
        displayName = "Mistral AI (Free)",
        chipLabel = "🌪️ Mistral",
        baseUrl = "https://api.mistral.ai/v1",
        apiKeyUrl = "https://console.mistral.ai/api-keys",
        apiKeyUrlLabel = "console.mistral.ai/api-keys",
        hasFreeTier = true,
        keyPlaceholder = "...",
        description = "🌪️ Mistral AI (La Plateforme): бесплатный тариф Experiment на Mistral Small, Codestral (код), Pixtral (Vision) и Mistral Large.",
        tip = "💡 Включите бесплатный план Experiment в консоли Mistral для работы без оплаты.",
        supportsVision = true
    ),
    NVIDIA_NIM(
        displayName = "NVIDIA NIM (Free)",
        chipLabel = "🟢 NVIDIA",
        baseUrl = "https://integrate.api.nvidia.com/v1",
        apiKeyUrl = "https://build.nvidia.com/explore/discover",
        apiKeyUrlLabel = "build.nvidia.com",
        hasFreeTier = true,
        keyPlaceholder = "nvapi-...",
        description = "🟢 NVIDIA Build / NIM: бесплатные API-кредиты на DeepSeek-R1, Qwen 2.5 Coder, Llama 3.3 70B и Nemotron.",
        tip = "💡 Откройте любую модель на build.nvidia.com и нажмите «Get API Key» — один ключ nvapi-... подходит ко всем моделям.",
        supportsVision = true
    ),
    COHERE(
        displayName = "Cohere (Free Trial)",
        chipLabel = "🤝 Cohere",
        baseUrl = "https://api.cohere.ai/compatibility/v1",
        apiKeyUrl = "https://dashboard.cohere.com/api-keys",
        apiKeyUrlLabel = "dashboard.cohere.com/api-keys",
        hasFreeTier = true,
        keyPlaceholder = "...",
        description = "🤝 Cohere: бесплатный Trial API-ключ для моделей семейства Command A / Command R+ с отличной поддержкой русского языка и анализа текстов.",
        tip = "💡 Trial-ключ выдаётся бесплатно сразу после регистрации (до 1000 запросов в месяц).",
        supportsVision = false
    ),
    DEEPSEEK(
        displayName = "DeepSeek API",
        chipLabel = "🐳 DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        apiKeyUrl = "https://platform.deepseek.com/api_keys",
        apiKeyUrlLabel = "platform.deepseek.com/api_keys",
        hasFreeTier = false,
        keyPlaceholder = "sk-...",
        description = "🐳 DeepSeek API: официальный сверхдешёвый API — deepseek-chat (DeepSeek V3) и deepseek-reasoner (DeepSeek R1 с рассуждениями).",
        tip = "💡 deepseek-chat — быстрая V3; deepseek-reasoner — R1 с пошаговыми рассуждениями 💭.",
        supportsVision = false
    ),
    OPENAI(
        displayName = "OpenAI",
        chipLabel = "🤖 OpenAI",
        baseUrl = "https://api.openai.com/v1",
        apiKeyUrl = "https://platform.openai.com/api-keys",
        apiKeyUrlLabel = "platform.openai.com/api-keys",
        hasFreeTier = false,
        keyPlaceholder = "sk-proj-...",
        description = "🤖 OpenAI API: официальный доступ к GPT-4.1, GPT-4.1-mini, GPT-4o, GPT-4o-mini и reasoning-моделям o3-mini / o4-mini.",
        tip = "💡 Поддерживает анализ изображений (Vision) и быстрый стриминг.",
        supportsVision = true
    ),
    ANTHROPIC(
        displayName = "Anthropic Claude",
        chipLabel = "🧬 Claude",
        baseUrl = "https://api.anthropic.com/v1",
        apiKeyUrl = "https://console.anthropic.com/settings/keys",
        apiKeyUrlLabel = "console.anthropic.com/settings/keys",
        hasFreeTier = false,
        keyPlaceholder = "sk-ant-...",
        description = "🧬 Anthropic Claude (нативный Messages API): Claude Sonnet 4, Claude 3.7 Sonnet (Extended Thinking), Claude 3.5 Haiku + Vision.",
        tip = "💡 Переключатель размышлений 💭 управляет режимом Extended Thinking для Claude 3.7 / 4.",
        supportsVision = true,
        isAnthropicNative = true
    ),
    XAI(
        displayName = "xAI Grok",
        chipLabel = "✖️ xAI Grok",
        baseUrl = "https://api.x.ai/v1",
        apiKeyUrl = "https://console.x.ai/",
        apiKeyUrlLabel = "console.x.ai",
        hasFreeTier = false,
        keyPlaceholder = "xai-...",
        description = "✖️ xAI API: доступ к Grok 3, Grok 3 Mini (с рассуждениями) и Grok 2 Vision.",
        tip = "💡 Получите API-ключ в xAI Console на console.x.ai.",
        supportsVision = true
    ),
    OPENCODE_ZEN(
        displayName = "OpenCode ZEN",
        chipLabel = "🧘 Zen",
        baseUrl = "https://opencode.ai/zen/v1",
        apiKeyUrl = "https://opencode.ai/auth",
        apiKeyUrlLabel = "opencode.ai/auth",
        hasFreeTier = false,
        keyPlaceholder = "sk-...",
        description = "🧘 OpenCode ZEN: доступ к моделям Qwen 3.6 Plus, Claude 3.7 Sonnet, GPT-4o, DeepSeek R1 по ключу OpenCode.",
        tip = "💡 Для платного аккаунта Zen рекомендуются: qwen3.6-plus, qwen3.8-flash, claude-3-7-sonnet, gpt-4o.",
        supportsVision = true
    ),
    OPENCODE_GO(
        displayName = "OpenCode GO",
        chipLabel = "🚀 Go",
        baseUrl = "https://opencode.ai/zen/go/v1",
        apiKeyUrl = "https://opencode.ai/auth",
        apiKeyUrlLabel = "opencode.ai/auth",
        hasFreeTier = false,
        keyPlaceholder = "sk-...",
        description = "🚀 OpenCode GO: открытые и кодинг-модели по подписке GO (DeepSeek V4 Pro, Kimi K2.6, Qwen 3.6).",
        tip = "💡 Модели доступны при наличии активной подписки OpenCode GO.",
        supportsVision = true
    ),
    CUSTOM_OPENAI(
        displayName = "Свой OpenAI API",
        chipLabel = "⚙️ Свой URL",
        baseUrl = "",
        apiKeyUrl = "https://openrouter.ai/keys",
        apiKeyUrlLabel = "Любой OpenAI-совместимый URL",
        hasFreeTier = true,
        keyPlaceholder = "API-ключ (опционально для Ollama/LM Studio)",
        description = "⚙️ Произвольный OpenAI-совместимый сервер: Together AI, Fireworks, SiliconFlow, Chutes, собственный прокси или локальный Ollama / LM Studio на localhost.",
        tip = "💡 Укажите Base URL до /v1: только HTTPS или HTTP для localhost/127.0.0.1 (например http://127.0.0.1:11434/v1 или https://api.together.xyz/v1).",
        supportsVision = true,
        requiresApiKey = false
    ),
    DEEPSEEK_WEB(
        displayName = "DeepSeek Web (без ключа)",
        chipLabel = "🐳 DeepSeek Web",
        baseUrl = "https://chat.deepseek.com",
        apiKeyUrl = "https://chat.deepseek.com",
        apiKeyUrlLabel = "chat.deepseek.com",
        hasFreeTier = true,
        keyPlaceholder = "",
        description = "🐳 Официальный веб-чат DeepSeek внутри приложения: без API-ключа, вход по email/паролю или номеру телефона, история диалогов вашего аккаунта.",
        tip = "💡 Сессия сохраняется после первого входа — повторно логиниться не нужно.",
        supportsVision = false,
        requiresApiKey = false
    )
}

/**
 * Restores a saved cloud provider without inventing a default.
 *
 * The legacy LOCAL_GGUF value is not part of the enum anymore; it is handled
 * only as an explicit migration input by [migrateProviderSelection].
 */
internal const val LEGACY_LOCAL_PROVIDER_VALUE = "LOCAL_GGUF"

internal fun providerFromSavedPreference(saved: String?): LLMProviderType? {
    return try {
        LLMProviderType.valueOf(saved?.trim()?.uppercase(Locale.US).orEmpty())
    } catch (_: Exception) {
        null
    }
}

/** Cloud providers only; the settings dialog never offers local models. */
internal fun providerChoices(): List<LLMProviderType> = LLMProviderType.values().toList()

/**
 * Applies the stage-C migration policy without performing network I/O.
 *
 * A valid saved cloud provider keeps its selection. For a legacy local/invalid
 * value, prefer the last explicitly used cloud provider when it is configured;
 * otherwise use a single configured cloud provider. With several configured
 * providers and no last-used hint, leave the selection empty rather than
 * arbitrarily choosing OpenRouter (or any other provider).
 */
internal fun migrateProviderSelection(
    saved: String?,
    lastCloudProvider: String?,
    configuredCloudProviders: List<LLMProviderType>
): LLMProviderType? {
    providerFromSavedPreference(saved)?.let { return it }

    // Missing/corrupt values on a new or already migrated install must stay
    // unselected. Only an explicitly legacy LOCAL_GGUF value triggers fallback
    // to a previously configured cloud provider.
    if (saved?.trim()?.equals(LEGACY_LOCAL_PROVIDER_VALUE, ignoreCase = true) != true) {
        return null
    }

    val configured = configuredCloudProviders.distinct()
    if (!lastCloudProvider.isNullOrBlank()) {
        // A stale or unknown last-used value is not evidence for another
        // provider. Ask the user instead of silently choosing a different API.
        val last = providerFromSavedPreference(lastCloudProvider)
        return last?.takeIf { it in configured }
    }
    return configured.singleOrNull()
}

data class ApiChatMessage(
    val role: String,
    val content: String,
    val imageDataUrls: List<String> = emptyList()
)

data class StreamCompletionResult(
    val finishReason: String? = null,
    val nativeToolCalls: List<AgentToolCall> = emptyList(),
    val receivedContentChars: Int = 0,
    val receivedReasoningChars: Int = 0,
    /** Exact output tokens from provider usage, when the stream supplies it. */
    val generatedTokenCount: Int? = null
)

/**
 * Универсальный клиент взаимодействия с облачными и локальными HTTP/HTTPS LLM API
 * (OpenAI-совместимые шлюзы + нативный Anthropic Messages API).
 */
object OpenCodeClient {
    private const val TAG = "OpenCodeClient"
    private const val APP_USER_AGENT = "LLM-Android/1.4.5"
    const val OPENCODE_USER_AGENT = "opencode/1.18.31 ai-sdk/provider-utils/4.0.40 runtime/bun/1.3.14"

    init {
        try {
            System.setProperty("http.agent", OPENCODE_USER_AGENT)
        } catch (_: Exception) {}
    }

    private const val BASE62_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private val secureRandom = java.security.SecureRandom()
    private var lastTimestamp = 0L
    private var counter = 0L
    private const val DEFAULT_CONTEXT_WINDOW_TOKENS = 32_768
    private val modelContextWindows = ConcurrentHashMap<String, Int>()
    private val modelInputWindows = ConcurrentHashMap<String, Int>()
    private val modelOutputTokens = ConcurrentHashMap<String, Int>()
    private val loadedModelCatalogs = ConcurrentHashMap.newKeySet<String>()
    private val resolvedModelMetadata = ConcurrentHashMap.newKeySet<String>()
    private val loadingModelCatalogs = ConcurrentHashMap.newKeySet<String>()

    @Synchronized
    fun generateOpenCodeId(prefix: String, desc: Boolean): String {
        val now = System.currentTimeMillis()
        if (now != lastTimestamp) {
            counter = 1L
            lastTimestamp = now
        } else {
            counter++
        }
        var v = now * 4096L + counter
        if (desc) {
            v = v.inv()
        }
        val hexBuilder = StringBuilder(12)
        for (i in 0 until 6) {
            val shift = 40 - 8 * i
            val byteVal = ((v ushr shift) and 0xFFL).toInt()
            hexBuilder.append(String.format(Locale.US, "%02x", byteVal))
        }
        val rndBuilder = StringBuilder(14)
        for (i in 0 until 14) {
            val idx = secureRandom.nextInt(BASE62_CHARS.length)
            rndBuilder.append(BASE62_CHARS[idx])
        }
        return prefix + hexBuilder.toString() + rndBuilder.toString()
    }

    fun generateSessionId(): String = generateOpenCodeId("ses_", desc = true)
    fun generateRequestId(): String = generateOpenCodeId("msg_", desc = false)

    val GEMINI_DEFAULT_MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.5-pro",
        "gemini-2.0-flash",
        "gemini-2.0-flash-lite"
    )

    val OPENROUTER_DEFAULT_MODELS = listOf(
        "deepseek/deepseek-r1:free",
        "deepseek/deepseek-chat-v3-0324:free",
        "meta-llama/llama-3.3-70b-instruct:free",
        "qwen/qwen3-235b-a22b:free",
        "qwen/qwen-2.5-coder-32b-instruct:free",
        "google/gemini-2.0-flash-exp:free",
        "mistralai/mistral-small-3.1-24b-instruct:free",
        "meta-llama/llama-3.1-8b-instruct:free"
    )

    val GROQ_DEFAULT_MODELS = listOf(
        "llama-3.3-70b-versatile",
        "meta-llama/llama-4-scout-17b-16e-instruct",
        "qwen/qwen3-32b",
        "deepseek-r1-distill-llama-70b",
        "llama-3.1-8b-instant",
        "gemma2-9b-it"
    )

    val CEREBRAS_DEFAULT_MODELS = listOf(
        "llama-3.3-70b",
        "qwen-3-32b",
        "llama3.1-8b"
    )

    val SAMBANOVA_DEFAULT_MODELS = listOf(
        "DeepSeek-V3-0324",
        "DeepSeek-R1",
        "Meta-Llama-3.3-70B-Instruct",
        "Qwen2.5-Coder-32B-Instruct",
        "Llama-3.2-11B-Vision-Instruct"
    )

    val GITHUB_DEFAULT_MODELS = listOf(
        "gpt-4o-mini",
        "gpt-4o",
        "DeepSeek-R1",
        "Meta-Llama-3.3-70B-Instruct",
        "Mistral-Large-2411",
        "Phi-4"
    )

    val HUGGINGFACE_DEFAULT_MODELS = listOf(
        "Qwen/Qwen2.5-72B-Instruct",
        "deepseek-ai/DeepSeek-R1",
        "meta-llama/Llama-3.3-70B-Instruct",
        "Qwen/Qwen2.5-Coder-32B-Instruct",
        "mistralai/Mistral-Small-24B-Instruct-2501"
    )

    val MISTRAL_DEFAULT_MODELS = listOf(
        "mistral-small-latest",
        "codestral-latest",
        "mistral-large-latest",
        "pixtral-12b-2409",
        "open-mistral-nemo"
    )

    val NVIDIA_DEFAULT_MODELS = listOf(
        "deepseek-ai/deepseek-r1",
        "meta/llama-3.3-70b-instruct",
        "qwen/qwen2.5-coder-32b-instruct",
        "nvidia/llama-3.1-nemotron-70b-instruct",
        "mistralai/mistral-large-2-instruct"
    )

    val COHERE_DEFAULT_MODELS = listOf(
        "command-a-03-2025",
        "command-r-plus-08-2024",
        "command-r-08-2024",
        "command-r7b-12-2024"
    )

    val DEEPSEEK_DEFAULT_MODELS = listOf(
        "deepseek-chat",
        "deepseek-reasoner"
    )

    val OPENAI_DEFAULT_MODELS = listOf(
        "gpt-4.1-mini",
        "gpt-4.1",
        "gpt-4o-mini",
        "gpt-4o",
        "o4-mini",
        "o3-mini"
    )

    val ANTHROPIC_DEFAULT_MODELS = listOf(
        "claude-sonnet-4-20250514",
        "claude-3-7-sonnet-20250219",
        "claude-3-5-haiku-20241022",
        "claude-3-5-sonnet-20241022"
    )

    val XAI_DEFAULT_MODELS = listOf(
        "grok-3-mini",
        "grok-3",
        "grok-2-vision-1212"
    )

    val GO_DEFAULT_MODELS = listOf(
        "deepseek-v4-pro",
        "kimi-k2.6",
        "qwen3.6-plus",
        "glm-5.1",
        "minimax-m3",
        "gpt-5.6-luna",
        "grok-4.6",
        "qwen2.5-coder-32b",
        "deepseek-v3"
    )

    val ZEN_DEFAULT_MODELS = listOf(
        "qwen3.6-plus",
        "qwen3.8-flash",
        "qwen3.8-max",
        "claude-3-7-sonnet",
        "claude-3-5-sonnet",
        "claude-haiku-4-5",
        "claude-fable-5-1",
        "gpt-4o",
        "gpt-4o-mini",
        "gpt-5.6-luna",
        "deepseek-r1",
        "deepseek-v3",
        "minimax-m3",
        "glm-5.1",
        "big-pickle",
        "space-bunny-free",
        "nemotron-3.5-lightning-free"
    )

    val CUSTOM_DEFAULT_MODELS = listOf(
        "llama3.2",
        "qwen2.5-coder",
        "deepseek-r1"
    )

    fun isFreeModel(provider: LLMProviderType, model: String): Boolean {
        return when (provider) {
            LLMProviderType.OPENROUTER -> model.contains(":free")
            LLMProviderType.OPENCODE_ZEN -> model == "big-pickle" || model.endsWith("-free")
            LLMProviderType.GEMINI,
            LLMProviderType.GROQ,
            LLMProviderType.CEREBRAS,
            LLMProviderType.SAMBANOVA,
            LLMProviderType.GITHUB_MODELS,
            LLMProviderType.HUGGINGFACE,
            LLMProviderType.MISTRAL,
            LLMProviderType.NVIDIA_NIM,
            LLMProviderType.COHERE -> true
            else -> false
        }
    }

    fun getDefaultModels(provider: LLMProviderType): List<String> {
        return when (provider) {
            LLMProviderType.DEEPSEEK_WEB -> emptyList()
            LLMProviderType.GEMINI -> GEMINI_DEFAULT_MODELS
            LLMProviderType.OPENROUTER -> OPENROUTER_DEFAULT_MODELS
            LLMProviderType.GROQ -> GROQ_DEFAULT_MODELS
            LLMProviderType.CEREBRAS -> CEREBRAS_DEFAULT_MODELS
            LLMProviderType.SAMBANOVA -> SAMBANOVA_DEFAULT_MODELS
            LLMProviderType.GITHUB_MODELS -> GITHUB_DEFAULT_MODELS
            LLMProviderType.HUGGINGFACE -> HUGGINGFACE_DEFAULT_MODELS
            LLMProviderType.MISTRAL -> MISTRAL_DEFAULT_MODELS
            LLMProviderType.NVIDIA_NIM -> NVIDIA_DEFAULT_MODELS
            LLMProviderType.COHERE -> COHERE_DEFAULT_MODELS
            LLMProviderType.DEEPSEEK -> DEEPSEEK_DEFAULT_MODELS
            LLMProviderType.OPENAI -> OPENAI_DEFAULT_MODELS
            LLMProviderType.ANTHROPIC -> ANTHROPIC_DEFAULT_MODELS
            LLMProviderType.XAI -> XAI_DEFAULT_MODELS
            LLMProviderType.OPENCODE_GO -> GO_DEFAULT_MODELS
            LLMProviderType.OPENCODE_ZEN -> ZEN_DEFAULT_MODELS
            LLMProviderType.CUSTOM_OPENAI -> CUSTOM_DEFAULT_MODELS
        }
    }

    fun getDefaultModel(provider: LLMProviderType): String {
        return getDefaultModels(provider).firstOrNull() ?: ""
    }

    private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1")

    /**
     * Returns null when [rawBaseUrl] is an acceptable custom OpenAI-compatible endpoint.
     * HTTPS is required for every remote host; plain HTTP is allowed only for loopback
     * servers so API keys are never sent in cleartext over a network.
     */
    fun customBaseUrlError(rawBaseUrl: String): String? {
        val raw = rawBaseUrl.trim()
        if (raw.isEmpty()) return "Укажите Base URL"
        val uri = try {
            java.net.URI(raw)
        } catch (_: Exception) {
            return "Некорректный Base URL"
        }
        val scheme = uri.scheme?.lowercase(Locale.US)
        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')
        if (host.isNullOrBlank()) return "Некорректный Base URL"
        if (uri.userInfo != null) return "Base URL не должен содержать логин или пароль"
        if (scheme == "https") return null
        if (scheme == "http" && host in LOOPBACK_HOSTS) return null
        return "Base URL должен использовать HTTPS (HTTP разрешён только для localhost/127.0.0.1)"
    }

    fun resolveBaseUrl(provider: LLMProviderType, customBaseUrl: String = ""): String {
        val raw = if (provider == LLMProviderType.CUSTOM_OPENAI) {
            val clean = customBaseUrl.trim()
            if (clean.isEmpty() || customBaseUrlError(clean) != null) return ""
            clean
        } else {
            provider.baseUrl
        }
        return raw.trimEnd('/')
    }

    /**
     * Context window reported by the provider for the selected model.
     * The fallback preserves the previous conservative budget when a provider
     * does not expose model metadata.
     */
    fun contextWindowTokens(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String = ""
    ): Int {
        return reportedContextWindowTokens(provider, model, customBaseUrl)
            ?: reportedInputWindowTokens(provider, model, customBaseUrl)
            ?: DEFAULT_CONTEXT_WINDOW_TOKENS
    }

    /** Actual catalog context limit (`limit.context`), without an input fallback. */
    fun contextLimitTokens(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String = ""
    ): Int? = reportedContextWindowTokens(provider, model, customBaseUrl)

    /** Reported input limit, before applying OpenCode's input/context cap. */
    fun inputWindowTokens(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String = ""
    ): Int? = reportedInputWindowTokens(provider, model, customBaseUrl)

    /** Reported output limit, when the provider catalog exposes it. */
    fun outputTokenLimit(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String = ""
    ): Int? = reportedOutputTokens(provider, model, customBaseUrl)

    /** True when at least one real window limit was reported, not a fallback. */
    fun hasReportedContextWindow(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String = ""
    ): Boolean = reportedContextWindowTokens(provider, model, customBaseUrl) != null ||
        reportedInputWindowTokens(provider, model, customBaseUrl) != null

    /**
     * Loads the provider catalog once when an agent run needs model metadata.
     * The catalog response is also used by the existing model picker.
     */
    fun ensureContextWindow(
        provider: LLMProviderType,
        apiKey: String,
        model: String,
        customBaseUrl: String = ""
    ): Int? {
        val cachedWindow = reportedContextWindowTokens(provider, model, customBaseUrl)
            ?: reportedInputWindowTokens(provider, model, customBaseUrl)
        if (provider == LLMProviderType.DEEPSEEK_WEB) {
            return cachedWindow
        }
        if (provider.requiresApiKey && apiKey.isBlank()) return cachedWindow
        if (resolveBaseUrl(provider, customBaseUrl).isBlank()) return cachedWindow

        val catalogKey = catalogKey(provider, customBaseUrl)
        val metadataKey = contextKey(provider, model, customBaseUrl)
        // An output-only entry is not enough to declare the input/context
        // metadata resolved. Keep retrying until a real context or input limit
        // has been seen; otherwise a partial catalog would permanently disable
        // the later context fetch.
        if (resolvedModelMetadata.contains(metadataKey) && cachedWindow != null) return cachedWindow
        // A loaded catalog is not enough when this particular model has no
        // metadata: an earlier model-picker request may have returned a
        // different/partial catalog. Refresh until a valid response has been
        // seen for this model, rather than caching a partial negative result.
        val cachedOutput = reportedOutputTokens(provider, model, customBaseUrl)
        if (cachedWindow != null && cachedOutput != null) {
            resolvedModelMetadata.add(metadataKey)
            return cachedWindow
        }
        if (!loadingModelCatalogs.add(catalogKey)) return cachedWindow
        return try {
            // fetchModels marks the catalog only after a valid, non-empty response.
            // Failed requests must remain retryable on the next agent run.
            fetchModels(provider, apiKey, customBaseUrl)
            val context = reportedContextWindowTokens(provider, model, customBaseUrl)
            val input = reportedInputWindowTokens(provider, model, customBaseUrl)
            if (loadedModelCatalogs.contains(catalogKey) &&
                (context != null || input != null)
            ) {
                // Output metadata is useful independently, but an output-only
                // response must not mark the input window as resolved.
                resolvedModelMetadata.add(metadataKey)
            }
            context ?: input
        } finally {
            loadingModelCatalogs.remove(catalogKey)
        }
    }

    private fun reportedContextWindowTokens(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String
    ): Int? = modelContextWindows[contextKey(provider, model, customBaseUrl)]

    private fun reportedInputWindowTokens(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String
    ): Int? = modelInputWindows[contextKey(provider, model, customBaseUrl)]

    private fun reportedOutputTokens(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String
    ): Int? = modelOutputTokens[contextKey(provider, model, customBaseUrl)]

    private fun catalogKey(provider: LLMProviderType, customBaseUrl: String): String =
        "${provider.name}|${resolveBaseUrl(provider, customBaseUrl)}"

    private fun contextKey(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String
    ): String = "${catalogKey(provider, customBaseUrl)}|${cleanModelId(provider, model)}"

    private fun rememberContextWindow(
        provider: LLMProviderType,
        model: String,
        customBaseUrl: String,
        item: JSONObject?
    ) {
        if (item == null) return
        val key = contextKey(provider, model, customBaseUrl)
        // The item is a fresh catalog representation. Do not retain a field
        // that disappeared from the latest response.
        modelContextWindows.remove(key)
        modelInputWindows.remove(key)
        modelOutputTokens.remove(key)
        extractContextWindowTokens(item)?.let { modelContextWindows[key] = it }
        extractInputWindowTokens(item)?.let { modelInputWindows[key] = it }
        extractOutputTokens(item)?.let { modelOutputTokens[key] = it }
    }

    private fun extractInputWindowTokens(item: JSONObject): Int? {
        val fields = listOf(
            "input",
            "input_tokens",
            "inputWindowTokens",
            "input_window_tokens",
            "max_input_tokens",
            "maxInputTokens"
        )
        for (field in fields) {
            positiveTokenCount(item.opt(field))?.let { return it }
        }
        for (containerName in listOf("limit", "limits", "context", "context_window")) {
            val container = item.optJSONObject(containerName) ?: continue
            for (field in listOf("input", "input_tokens", "max_input_tokens")) {
                positiveTokenCount(container.opt(field))?.let { return it }
            }
        }
        return null
    }

    private fun extractOutputTokens(item: JSONObject): Int? {
        val fields = listOf(
            "output",
            "output_tokens",
            "outputTokens",
            "max_output_tokens",
            "maxOutputTokens",
            "max_tokens",
            "maxTokens"
        )
        for (field in fields) {
            positiveTokenCount(item.opt(field))?.let { return it }
        }
        for (containerName in listOf("limit", "limits", "context", "context_window")) {
            val container = item.optJSONObject(containerName) ?: continue
            for (field in listOf("output", "output_tokens", "max_output_tokens", "max_tokens")) {
                positiveTokenCount(container.opt(field))?.let { return it }
            }
        }
        return null
    }

    private fun extractContextWindowTokens(item: JSONObject): Int? {
        val fields = listOf(
            "context_length",
            "contextLength",
            "context_window_tokens",
            "contextWindowTokens",
            "max_context_tokens",
            "maxContextTokens",
            "context_window",
            "max_context_length",
            "maxContextLength",
            "context"
        )
        for (field in fields) {
            positiveTokenCount(item.opt(field))?.let { return it }
        }
        // OpenCode-compatible catalogs expose these values as limit.context.
        for (containerName in listOf("limit", "limits", "context", "context_window")) {
            val container = item.optJSONObject(containerName) ?: continue
            for (field in listOf(
                "context",
                "context_length",
                "context_window_tokens",
                "context_window",
                "max_context_tokens"
            )) {
                positiveTokenCount(container.opt(field))?.let { return it }
            }
        }
        return null
    }

    private fun positiveTokenCount(value: Any?): Int? {
        val tokens = when (value) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        } ?: return null
        if (tokens <= 0) return null
        return tokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * Запрос актуального каталога моделей с сервера провайдера (GET /models).
     */
    fun fetchModels(
        provider: LLMProviderType,
        apiKey: String,
        customBaseUrl: String = ""
    ): List<String> {
        // Веб-провайдер не имеет REST-каталога моделей: работаем через сайт
        if (provider == LLMProviderType.DEEPSEEK_WEB) return emptyList()
        if (provider.requiresApiKey && apiKey.isBlank()) return getDefaultModels(provider)

        val base = resolveBaseUrl(provider, customBaseUrl)
        if (base.isBlank()) return getDefaultModels(provider)

        // A refresh invalidates both the catalog-valid marker and per-model
        // resolution markers. If the request fails, the next agent run retries
        // instead of treating stale metadata as a successful refresh.
        val catalog = catalogKey(provider, customBaseUrl)
        val metadataPrefix = "$catalog|"
        loadedModelCatalogs.remove(catalog)
        resolvedModelMetadata.toList().filter { it.startsWith(metadataPrefix) }.forEach {
            resolvedModelMetadata.remove(it)
        }
        listOf(modelContextWindows, modelInputWindows, modelOutputTokens).forEach { cache ->
            cache.keys.filter { it.startsWith(metadataPrefix) }.forEach { cache.remove(it) }
        }

        val endpoint = "$base/models"
        var conn: HttpURLConnection? = null
        try {
            val url = URL(endpoint)
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"

            val rawKey = apiKey.removePrefix("Bearer ").removePrefix("bearer ").trim()
            conn.setRequestProperty("Accept", "application/json")

            if (provider.isAnthropicNative) {
                conn.setRequestProperty("x-api-key", rawKey)
                conn.setRequestProperty("anthropic-version", "2023-06-01")
                conn.setRequestProperty("User-Agent", APP_USER_AGENT)
            } else {
                if (rawKey.isNotEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer $rawKey")
                }
                applyProviderHeaders(conn, provider, rawKey)
            }

            conn.connectTimeout = 10000
            conn.readTimeout = 15000

            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $responseCode"
                Log.w(TAG, "Ошибка fetchModels ${provider.name} ($responseCode): ${err.take(200)}")
                return getDefaultModels(provider)
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val list = mutableListOf<String>()
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) {
                val array = JSONArray(trimmed)
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i)
                    val id = if (item != null) {
                        item.optString("id").ifBlank { item.optString("name") }
                    } else {
                        array.optString(i)
                    }
                    if (id.isNotBlank()) {
                        val cleanId = cleanModelId(provider, id)
                        list.add(cleanId)
                        rememberContextWindow(provider, cleanId, customBaseUrl, item)
                    }
                }
            } else if (trimmed.startsWith("{")) {
                val json = JSONObject(trimmed)
                val array = json.optJSONArray("data") ?: json.optJSONArray("models")
                if (array != null) {
                    for (i in 0 until array.length()) {
                        val item = array.optJSONObject(i)
                        val id = if (item != null) {
                            item.optString("id").ifBlank { item.optString("name") }
                        } else {
                            array.optString(i)
                        }
                        if (id.isNotBlank()) {
                            val cleanId = cleanModelId(provider, id)
                            list.add(cleanId)
                            rememberContextWindow(provider, cleanId, customBaseUrl, item)
                        }
                    }
                }
            }

            if (list.isEmpty()) return getDefaultModels(provider)

            // Only a valid, non-empty catalog is cacheable. HTTP errors and
            // fallback responses deliberately do not populate this set.
            loadedModelCatalogs.add(catalogKey(provider, customBaseUrl))

            return when (provider) {
                LLMProviderType.OPENROUTER -> {
                    val freeModels = list.filter { it.contains(":free") }.sorted()
                    val otherModels = list.filter { !it.contains(":free") }.sorted()
                    (freeModels + otherModels).distinct()
                }
                LLMProviderType.DEEPSEEK -> (DEEPSEEK_DEFAULT_MODELS + list).distinct()
                LLMProviderType.GEMINI -> {
                    val chatModels = list.filter {
                        it.contains("gemini", ignoreCase = true) &&
                            !it.contains("embedding", ignoreCase = true)
                    }
                    (GEMINI_DEFAULT_MODELS + chatModels).distinct()
                }
                else -> (getDefaultModels(provider) + list.sorted()).distinct()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ошибка получения моделей ${provider.name}: ${e.message}")
            return getDefaultModels(provider)
        } finally {
            conn?.disconnect()
        }
    }

    private fun cleanModelId(provider: LLMProviderType, id: String): String {
        return if (provider == LLMProviderType.GEMINI) {
            id.removePrefix("models/").trim()
        } else {
            id.trim()
        }
    }

    private fun applyProviderHeaders(conn: HttpURLConnection, provider: LLMProviderType, rawKey: String) {
        when (provider) {
            LLMProviderType.OPENROUTER -> {
                conn.setRequestProperty("User-Agent", APP_USER_AGENT)
                conn.setRequestProperty("HTTP-Referer", "https://github.com/klischa85/LLM")
                conn.setRequestProperty("X-Title", "LLM Android Assistant")
            }
            LLMProviderType.OPENCODE_GO, LLMProviderType.OPENCODE_ZEN -> {
                val sessionId = generateSessionId()
                val requestId = generateRequestId()
                conn.setRequestProperty("x-api-key", rawKey)
                conn.setRequestProperty("User-Agent", OPENCODE_USER_AGENT)
                conn.setRequestProperty("x-opencode-client", "cli")
                conn.setRequestProperty("x-opencode-project", "global")
                conn.setRequestProperty("x-opencode-session", sessionId)
                conn.setRequestProperty("x-opencode-request", requestId)
                conn.setRequestProperty("x-session-id", sessionId)
                conn.setRequestProperty("x-session-affinity", sessionId)
            }
            else -> {
                conn.setRequestProperty("User-Agent", APP_USER_AGENT)
            }
        }
    }

    /**
     * Потоковая генерация ответа через Server-Sent Events (SSE).
     * Поддерживает Vision, отключение/включение режима размышления (`thinkingEnabled`),
     * произвольный Base URL (`CUSTOM_OPENAI`) и нативный Anthropic Messages API.
     */
    @Suppress("UNUSED_PARAMETER")
    fun streamChatCompletions(
        provider: LLMProviderType,
        apiKey: String,
        model: String,
        messages: List<ApiChatMessage>,
        conversationId: String = "",
        temperature: Float = 0.7f,
        customBaseUrl: String = "",
        thinkingEnabled: Boolean = true,
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        tools: List<ToolDefinition> = emptyList(),
        maxTokens: Int? = null
    ): StreamCompletionResult {
        require(maxTokens == null || maxTokens > 0) { "maxTokens must be positive" }
        val hasImages = messages.any { it.imageDataUrls.isNotEmpty() }
        val allowVision = hasImages && provider.supportsVision

        if (provider.isAnthropicNative) {
            return executeAnthropicWithFallbacks(
                apiKey = apiKey,
                model = model,
                messages = messages,
                temperature = temperature,
                includeImages = allowVision,
                thinkingEnabled = thinkingEnabled,
                tools = tools,
                onToken = onToken,
                isCancelled = isCancelled,
                maxTokens = maxTokens,
            )
        }

        return executeOpenAiWithFallbacks(
            provider = provider,
            apiKey = apiKey,
            model = model,
            messages = messages,
            temperature = temperature,
            customBaseUrl = customBaseUrl,
            includeImages = allowVision,
            thinkingEnabled = thinkingEnabled,
            includeThinkingControlParam = true,
            tools = tools,
            onToken = onToken,
            isCancelled = isCancelled,
            maxTokens = maxTokens,
        )
    }

    private class VisionNotSupportedException(message: String) : Exception(message)
    private class ThinkingParamNotSupportedException(message: String) : Exception(message)
    private class ToolsNotSupportedException(message: String) : Exception(message)
    private class MaxTokensNotSupportedException(message: String) : Exception(message)
    private class StreamOptionsNotSupportedException(message: String) : Exception(message)

    private fun executeOpenAiWithFallbacks(
        provider: LLMProviderType,
        apiKey: String,
        model: String,
        messages: List<ApiChatMessage>,
        temperature: Float,
        customBaseUrl: String,
        includeImages: Boolean,
        thinkingEnabled: Boolean,
        includeThinkingControlParam: Boolean,
        tools: List<ToolDefinition> = emptyList(),
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        maxTokens: Int? = null
    ): StreamCompletionResult {
        var imagesEnabled = includeImages
        var thinkingParamEnabled = includeThinkingControlParam
        var toolsEnabled = tools
        var usageEnabled = true

        // Each fallback is applied at most once. A retry can itself reject a
        // different optional field, so keep the loop instead of nesting catches.
        while (true) {
            try {
                return executeOpenAiStreamRequest(
                    provider = provider,
                    apiKey = apiKey,
                    model = model,
                    messages = messages,
                    temperature = temperature,
                    customBaseUrl = customBaseUrl,
                    includeImages = imagesEnabled,
                    thinkingEnabled = thinkingEnabled,
                    includeThinkingControlParam = thinkingParamEnabled,
                    tools = toolsEnabled,
                    onToken = onToken,
                    isCancelled = isCancelled,
                    maxTokens = maxTokens,
                    includeUsage = usageEnabled,
                )
            } catch (e: VisionNotSupportedException) {
                if (!imagesEnabled) throw e
                Log.w(TAG, "Модель '$model' (${provider.displayName}) не поддерживает Vision (${e.message}). Откат на текст.")
                imagesEnabled = false
            } catch (e: ThinkingParamNotSupportedException) {
                if (!thinkingParamEnabled) throw e
                Log.w(TAG, "Провайдер ${provider.displayName} не принял параметр thinking (${e.message}). Повтор без него.")
                thinkingParamEnabled = false
            } catch (e: ToolsNotSupportedException) {
                if (toolsEnabled.isEmpty()) throw e
                // Шлюз не отдаёт нативный tool calling — текстовый <tool_call> остаётся рабочим путём.
                Log.w(TAG, "Провайдер ${provider.displayName} не принял tools (${e.message}). Повтор без tools.")
                toolsEnabled = emptyList()
            } catch (e: MaxTokensNotSupportedException) {
                // Silently retrying without max_tokens would discard the caller's
                // output budget. Other optional fields can fall back safely; this
                // one must remain an explicit provider error.
                Log.w(TAG, "Провайдер ${provider.displayName} не принял max_tokens; запрошенный лимит сохранён как ошибка.")
                throw e
            } catch (e: StreamOptionsNotSupportedException) {
                if (!usageEnabled) throw e
                Log.w(TAG, "Провайдер ${provider.displayName} не поддерживает usage в стриме; используем оценку текста.")
                usageEnabled = false
            }
        }
    }

    private fun executeOpenAiStreamRequest(
        provider: LLMProviderType,
        apiKey: String,
        model: String,
        messages: List<ApiChatMessage>,
        temperature: Float,
        customBaseUrl: String,
        includeImages: Boolean,
        thinkingEnabled: Boolean,
        includeThinkingControlParam: Boolean,
        tools: List<ToolDefinition> = emptyList(),
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        maxTokens: Int? = null,
        includeUsage: Boolean = true
    ): StreamCompletionResult {
        val base = resolveBaseUrl(provider, customBaseUrl)
        if (base.isBlank()) {
            val detail = if (provider == LLMProviderType.CUSTOM_OPENAI && customBaseUrl.isNotBlank()) {
                customBaseUrlError(customBaseUrl) ?: "Некорректный Base URL."
            } else {
                "Не указан Base URL для ${provider.displayName}."
            }
            throw Exception(detail)
        }
        val endpoint = "$base/chat/completions"
        var conn: HttpURLConnection? = null
        try {
            val lowerModel = model.lowercase(Locale.US)
            val skipTemperature =
                (provider == LLMProviderType.DEEPSEEK && lowerModel.contains("reasoner")) ||
                    (provider == LLMProviderType.OPENAI && (
                        lowerModel.startsWith("o1") ||
                            lowerModel.startsWith("o3") ||
                            lowerModel.startsWith("o4")
                        ))

            val url = URL(endpoint)
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"

            val rawKey = apiKey.removePrefix("Bearer ").removePrefix("bearer ").trim()
            if (rawKey.isNotEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer $rawKey")
            }
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "text/event-stream")
            applyProviderHeaders(conn, provider, rawKey)

            conn.doOutput = true
            conn.connectTimeout = 20000
            conn.readTimeout = 120000

            var attachedThinkingParam = false
            val rootJson = JSONObject().apply {
                put("model", model)
                put("stream", true)
                if (includeUsage) {
                    put("stream_options", JSONObject().put("include_usage", true))
                }
                if (maxTokens != null) {
                    put("max_tokens", maxTokens)
                }
                if (!skipTemperature) {
                    put("temperature", temperature.toDouble())
                }
                // Аккуратное управление режимом размышления на поддерживаемых провайдерах
                if (includeThinkingControlParam && !thinkingEnabled) {
                    when (provider) {
                        LLMProviderType.OPENROUTER -> {
                            put("reasoning", JSONObject().apply { put("exclude", true) })
                            attachedThinkingParam = true
                        }
                        LLMProviderType.GEMINI -> {
                            if (lowerModel.contains("2.5")) {
                                put("reasoning_effort", "none")
                                attachedThinkingParam = true
                            }
                        }
                        else -> Unit
                    }
                }

                val msgsArr = JSONArray()
                for (m in messages) {
                    msgsArr.put(JSONObject().apply {
                        put("role", m.role)
                        if (includeImages && m.imageDataUrls.isNotEmpty() && m.role == "user") {
                            val parts = JSONArray()
                            parts.put(JSONObject().apply {
                                put("type", "text")
                                put("text", m.content)
                            })
                            for (imgUrl in m.imageDataUrls) {
                                parts.put(JSONObject().apply {
                                    put("type", "image_url")
                                    put("image_url", JSONObject().apply {
                                        put("url", imgUrl)
                                    })
                                })
                            }
                            put("content", parts)
                        } else {
                            put("content", m.content)
                        }
                    })
                }
                put("messages", msgsArr)
                if (tools.isNotEmpty()) {
                    put("tools", com.klischa.llmnotes.agent.ToolRegistry.toOpenAiTools(tools))
                    put("tool_choice", "auto")
                }
            }

            conn.outputStream.use { os ->
                os.write(rootJson.toString().toByteArray(Charsets.UTF_8))
            }

            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $responseCode"
                val cleanErr = extractCleanApiError(err)

                if (includeUsage && responseCode in listOf(400, 422)) {
                    val low = cleanErr.lowercase(Locale.US)
                    val namesStreamOptions = low.contains("stream_options") ||
                        low.contains("include_usage")
                    val namesUsage = namesStreamOptions || low.contains("usage")
                    val rejectsParameter = low.contains("unknown") ||
                        low.contains("unrecognized") || low.contains("not supported") ||
                        low.contains("unsupported") || low.contains("invalid parameter")
                    if (namesStreamOptions || (namesUsage && rejectsParameter)) {
                        throw StreamOptionsNotSupportedException(cleanErr)
                    }
                }

                if (maxTokens != null && responseCode in listOf(400, 422)) {
                    val low = cleanErr.lowercase(Locale.US)
                    val namesOutputLimit = low.contains("max_tokens") ||
                        low.contains("max tokens") || low.contains("max_completion_tokens")
                    val rejectsParameter = low.contains("unknown") ||
                        low.contains("unrecognized") || low.contains("not supported") ||
                        low.contains("unsupported") || low.contains("invalid parameter")
                    if (namesOutputLimit && rejectsParameter) {
                        throw MaxTokensNotSupportedException(cleanErr)
                    }
                }

                if (attachedThinkingParam && responseCode in listOf(400, 422)) {
                    val low = cleanErr.lowercase(Locale.US)
                    if (low.contains("reasoning") || low.contains("thinking") ||
                        low.contains("unknown") || low.contains("unrecognized") ||
                        low.contains("extra") || low.contains("not supported") ||
                        low.contains("invalid")
                    ) {
                        throw ThinkingParamNotSupportedException(cleanErr)
                    }
                }

                if (tools.isNotEmpty() && responseCode in listOf(400, 422)) {
                    val low = cleanErr.lowercase(Locale.US)
                    if (low.contains("tool")) {
                        throw ToolsNotSupportedException(cleanErr)
                    }
                }

                if (includeImages && responseCode in listOf(400, 404, 415, 422)) {
                    val low = cleanErr.lowercase(Locale.US)
                    if (low.contains("image") || low.contains("vision") || low.contains("multimodal") ||
                        low.contains("content") || low.contains("unsupported") || low.contains("array")
                    ) {
                        throw VisionNotSupportedException(cleanErr)
                    }
                }

                throw Exception("Ошибка ${provider.displayName} ($responseCode): ${buildErrorTip(provider, model, responseCode, cleanErr)}")
            }

            var finishReason: String? = null
            var receivedContentChars = 0
            var receivedReasoningChars = 0
            var generatedTokenCount: Int? = null
            val nativeToolNames = linkedMapOf<Int, StringBuilder>()
            val nativeToolArgs = linkedMapOf<Int, StringBuilder>()
            var streamErrorMessage: String? = null

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                var isThinking = false
                var hasStartedContent = false
                while (reader.readLine().also { line = it } != null) {
                    if (isCancelled()) break
                    val l = line?.trim() ?: continue
                    if (l.isEmpty() || l.startsWith(":")) continue

                    if (l.startsWith("data:")) {
                        val payload = l.removePrefix("data:").trim()
                        if (payload == "[DONE]") break
                        val chunkJson = try {
                            JSONObject(payload)
                        } catch (_: Exception) {
                            continue
                        }

                        StreamResultPolicy.outputTokenCount(chunkJson.optJSONObject("usage"))?.let {
                            generatedTokenCount = it
                        }

                        if (chunkJson.has("error") && !chunkJson.isNull("error")) {
                            val errObj = chunkJson.optJSONObject("error")
                            streamErrorMessage = errObj?.optString("message")
                                ?.takeIf { it.isNotBlank() }
                                ?: chunkJson.optString("error").takeIf { it.isNotBlank() }
                                ?: "Неизвестная ошибка потока"
                            break
                        }

                        val choices = chunkJson.optJSONArray("choices")
                        if (choices != null && choices.length() > 0) {
                            val choice = choices.getJSONObject(0)
                            val fr = choice.optString("finish_reason", "")
                            if (fr.isNotBlank() && fr != "null") {
                                finishReason = fr
                            }

                            val delta = choice.optJSONObject("delta")
                            val content = if (delta != null && !delta.isNull("content")) {
                                val s = delta.optString("content", "")
                                if (s == "null") "" else s
                            } else ""

                            val reasoning = when {
                                delta != null && !delta.isNull("reasoning_content") -> {
                                    val s = delta.optString("reasoning_content", "")
                                    if (s == "null") "" else s
                                }
                                delta != null && !delta.isNull("reasoning") -> {
                                    val s = delta.optString("reasoning", "")
                                    if (s == "null") "" else s
                                }
                                else -> ""
                            }

                            val toolCallsArr = delta?.optJSONArray("tool_calls")
                            if (toolCallsArr != null) {
                                for (ti in 0 until toolCallsArr.length()) {
                                    val tcObj = toolCallsArr.optJSONObject(ti) ?: continue
                                    val tcIdx = tcObj.optInt("index", ti)
                                    val fn = tcObj.optJSONObject("function")
                                    val fnName = fn?.optString("name", "").orEmpty()
                                    val arguments = fn?.opt("arguments")
                                    val fnArgs = when {
                                        arguments is JSONObject -> arguments.toString()
                                        else -> fn?.optString("arguments", "").orEmpty()
                                    }
                                    if (fnName.isNotEmpty()) {
                                        nativeToolNames.getOrPut(tcIdx) { StringBuilder() }.append(fnName)
                                    }
                                    if (fnArgs.isNotEmpty()) {
                                        nativeToolArgs.getOrPut(tcIdx) { StringBuilder() }.append(fnArgs)
                                    }
                                }
                            }

                            if (reasoning.isNotEmpty()) {
                                val cleanReasoning = reasoning
                                    .replace("<think>", "", ignoreCase = true)
                                    .replace("</think>", "", ignoreCase = true)
                                if (cleanReasoning.isNotEmpty()) {
                                    receivedReasoningChars += cleanReasoning.length
                                    if (thinkingEnabled) {
                                        if (!isThinking && !hasStartedContent) {
                                            isThinking = true
                                            onToken("<think>\n")
                                        }
                                        if (isThinking) {
                                            onToken(cleanReasoning)
                                        }
                                    }
                                }
                            }
                            if (content.isNotEmpty()) {
                                if (isThinking && content.isBlank()) {
                                    continue
                                }
                                var emitContent = content
                                if (isThinking) {
                                    isThinking = false
                                    hasStartedContent = true
                                    onToken("\n</think>\n")
                                    val trimmedLead = emitContent.trimStart()
                                    if (trimmedLead.startsWith("</think>", ignoreCase = true)) {
                                        emitContent = trimmedLead.substring("</think>".length)
                                    }
                                } else {
                                    hasStartedContent = true
                                }
                                if (emitContent.isNotEmpty()) {
                                    receivedContentChars += emitContent.length
                                    onToken(emitContent)
                                }
                            }
                        }
                    }
                }
                if (isThinking) {
                    onToken("\n</think>\n")
                }
            }

            if (streamErrorMessage != null && receivedContentChars == 0 && nativeToolNames.isEmpty()) {
                throw Exception("Ошибка ${provider.displayName}: $streamErrorMessage")
            }

            val assembledNativeCalls = mutableListOf<AgentToolCall>()
            for ((idx, nameSb) in nativeToolNames) {
                val rawName = nameSb.toString().trim().lowercase(Locale.US)
                if (rawName.isBlank()) continue
                val toolName = when (rawName) {
                    "bash", "shell", "termux", "terminal", "exec" -> "run_termux"
                    else -> rawName
                }
                val argsStr = nativeToolArgs[idx]?.toString()?.trim().orEmpty()
                val argsObj = try {
                    if (argsStr.isNotEmpty()) JSONObject(argsStr) else JSONObject()
                } catch (_: Exception) {
                    JSONObject()
                }
                assembledNativeCalls.add(
                    AgentToolCall(
                        tool = toolName,
                        args = argsObj,
                        rawJson = argsStr.ifBlank { "{}" }
                    )
                )
            }

            generatedTokenCount = StreamResultPolicy.normalizeGeneratedTokenCount(
                generatedTokenCount,
                receivedContentChars > 0 || receivedReasoningChars > 0 || nativeToolNames.isNotEmpty()
            )
            return StreamCompletionResult(
                finishReason = finishReason,
                nativeToolCalls = assembledNativeCalls,
                receivedContentChars = receivedContentChars,
                receivedReasoningChars = receivedReasoningChars,
                generatedTokenCount = generatedTokenCount
            )
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Нативная поддержка Anthropic Messages API (`/v1/messages`) с SSE, Vision и Extended Thinking.
     */
    private fun executeAnthropicWithFallbacks(
        apiKey: String,
        model: String,
        messages: List<ApiChatMessage>,
        temperature: Float,
        includeImages: Boolean,
        thinkingEnabled: Boolean,
        tools: List<ToolDefinition> = emptyList(),
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        maxTokens: Int? = null
    ): StreamCompletionResult {
        val lower = model.lowercase(Locale.US)
        val supportsExtendedThinking = thinkingEnabled && (
            lower.contains("3-7") || lower.contains("claude-sonnet-4") ||
                lower.contains("claude-opus-4") || lower.contains("claude-4")
            )
        var imagesEnabled = includeImages
        var extendedThinkingEnabled = supportsExtendedThinking
        var toolsEnabled = tools

        // Apply each optional-field fallback at most once. In particular, a
        // vision retry can also reject thinking or tools, so nested catches
        // would miss failures and repeated recursion could grow without bound.
        while (true) {
            try {
                return executeAnthropicStreamRequest(
                    apiKey = apiKey,
                    model = model,
                    messages = messages,
                    temperature = temperature,
                    includeImages = imagesEnabled,
                    enableExtendedThinking = extendedThinkingEnabled,
                    thinkingVisible = thinkingEnabled,
                    tools = toolsEnabled,
                    onToken = onToken,
                    isCancelled = isCancelled,
                    maxTokens = maxTokens,
                )
            } catch (e: ThinkingParamNotSupportedException) {
                if (!extendedThinkingEnabled) throw e
                Log.w(TAG, "Anthropic Extended Thinking отклонён (${e.message}), повтор без thinking.")
                extendedThinkingEnabled = false
            } catch (e: VisionNotSupportedException) {
                if (!imagesEnabled) throw e
                Log.w(TAG, "Anthropic Vision отклонён (${e.message}), повтор в текстовом режиме.")
                imagesEnabled = false
                extendedThinkingEnabled = false
            } catch (e: ToolsNotSupportedException) {
                if (toolsEnabled.isEmpty()) throw e
                Log.w(TAG, "Anthropic tools отклонены (${e.message}), повтор с текстовым протоколом.")
                toolsEnabled = emptyList()
            }
        }
    }

    private fun executeAnthropicStreamRequest(
        apiKey: String,
        model: String,
        messages: List<ApiChatMessage>,
        temperature: Float,
        includeImages: Boolean,
        enableExtendedThinking: Boolean,
        thinkingVisible: Boolean,
        tools: List<ToolDefinition> = emptyList(),
        onToken: (String) -> Unit,
        isCancelled: () -> Boolean,
        maxTokens: Int? = null
    ): StreamCompletionResult {
        val endpoint = "${LLMProviderType.ANTHROPIC.baseUrl}/messages"
        var conn: HttpURLConnection? = null
        try {
            val rawKey = apiKey.removePrefix("Bearer ").removePrefix("bearer ").trim()
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("x-api-key", rawKey)
                setRequestProperty("anthropic-version", "2023-06-01")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("User-Agent", APP_USER_AGENT)
                doOutput = true
                connectTimeout = 20000
                readTimeout = 120000
            }

            val systemParts = mutableListOf<String>()
            val nonSystem = mutableListOf<ApiChatMessage>()
            for (m in messages) {
                if (m.role == "system") {
                    if (m.content.isNotBlank()) systemParts.add(m.content)
                } else {
                    nonSystem.add(m)
                }
            }

            val rootJson = JSONObject().apply {
                put("model", model)
                put("stream", true)
                put("max_tokens", maxTokens ?: if (enableExtendedThinking) 8192 else 4096)
                if (enableExtendedThinking) {
                    val thinkingBudget = if (maxTokens != null) {
                        minOf(3072, (maxTokens - 1).coerceAtLeast(1))
                    } else {
                        3072
                    }
                    put("thinking", JSONObject().apply {
                        put("type", "enabled")
                        put("budget_tokens", thinkingBudget)
                    })
                    put("temperature", 1.0) // Требование Anthropic API при включённом thinking
                } else {
                    put("temperature", temperature.toDouble().coerceIn(0.0, 1.0))
                }
                if (systemParts.isNotEmpty()) {
                    put("system", systemParts.joinToString("\n\n"))
                }

                if (tools.isNotEmpty()) {
                    put("tools", AnthropicToolProtocol.toTools(tools))
                    put("tool_choice", JSONObject().apply { put("type", "auto") })
                }
                put(
                    "messages",
                    AnthropicToolProtocol.toMessages(
                        messages = nonSystem,
                        includeImages = includeImages,
                        convertToolHistory = tools.isNotEmpty(),
                    ),
                )
            }

            conn.outputStream.use { os ->
                os.write(rootJson.toString().toByteArray(Charsets.UTF_8))
            }

            val responseCode = conn.responseCode
            if (responseCode !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $responseCode"
                val cleanErr = extractCleanApiError(err)
                val low = cleanErr.lowercase(Locale.US)
                if (tools.isNotEmpty() && responseCode in listOf(400, 422) && low.contains("tool")) {
                    throw ToolsNotSupportedException(cleanErr)
                }
                if (enableExtendedThinking && responseCode == 400 && (low.contains("thinking") || low.contains("budget"))) {
                    throw ThinkingParamNotSupportedException(cleanErr)
                }
                if (includeImages && responseCode in listOf(400, 415, 422) && (low.contains("image") || low.contains("vision"))) {
                    throw VisionNotSupportedException(cleanErr)
                }
                throw Exception("Ошибка Anthropic Claude ($responseCode): ${buildErrorTip(LLMProviderType.ANTHROPIC, model, responseCode, cleanErr)}")
            }

            var finishReason: String? = null
            var receivedContentChars = 0
            var receivedReasoningChars = 0
            var generatedTokenCount: Int? = null
            var isThinking = false
            val nativeToolNames = linkedMapOf<Int, StringBuilder>()
            val nativeToolArgs = linkedMapOf<Int, StringBuilder>()
            val nativeToolArgsFromDelta = mutableSetOf<Int>()

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (isCancelled()) break
                    val l = line?.trim() ?: continue
                    if (!l.startsWith("data:")) continue
                    val payload = l.removePrefix("data:").trim()
                    if (payload == "[DONE]" || payload.isEmpty()) continue
                    val ev = try {
                        JSONObject(payload)
                    } catch (_: Exception) {
                        continue
                    }

                    StreamResultPolicy.anthropicUsagePayload(ev)?.let { usage ->
                        StreamResultPolicy.outputTokenCount(usage)?.let { generatedTokenCount = it }
                    }

                    when (ev.optString("type")) {
                        "error" -> {
                            val errMsg = ev.optJSONObject("error")?.optString("message") ?: "Ошибка потока Anthropic"
                            throw Exception("Ошибка Anthropic Claude: $errMsg")
                        }
                        "content_block_start" -> {
                            val block = ev.optJSONObject("content_block") ?: continue
                            if (block.optString("type") != "tool_use") continue
                            val index = block.optInt("index", ev.optInt("index", -1))
                            if (index < 0) continue
                            nativeToolNames[index] = StringBuilder(block.optString("name"))
                            when (val input = block.opt("input")) {
                                is JSONObject -> {
                                    if (input.length() > 0) {
                                        nativeToolArgs[index] = StringBuilder(input.toString())
                                    }
                                }
                                is String -> {
                                    if (input.isNotBlank()) {
                                        nativeToolArgs[index] = StringBuilder(input)
                                    }
                                }
                            }
                        }
                        "content_block_delta" -> {
                            val delta = ev.optJSONObject("delta") ?: continue
                            if (delta.optString("type") == "input_json_delta") {
                                val index = delta.optInt("index", ev.optInt("index", -1))
                                val partialJson = delta.optString("partial_json", "")
                                if (index >= 0 && partialJson.isNotEmpty()) {
                                    // A start block may contain an empty input object;
                                    // deltas contain the actual partial JSON document.
                                    if (nativeToolArgsFromDelta.add(index)) {
                                        nativeToolArgs.remove(index)
                                    }
                                    nativeToolArgs.getOrPut(index) { StringBuilder() }.append(partialJson)
                                }
                                continue
                            }
                            when (delta.optString("type")) {
                                "thinking_delta" -> {
                                    val t = delta.optString("thinking", "")
                                    if (t.isNotEmpty()) {
                                        receivedReasoningChars += t.length
                                        if (thinkingVisible) {
                                            if (!isThinking) {
                                                isThinking = true
                                                onToken("<think>\n")
                                            }
                                            onToken(t)
                                        }
                                    }
                                }
                                "text_delta" -> {
                                    val txt = delta.optString("text", "")
                                    if (txt.isNotEmpty()) {
                                        if (isThinking) {
                                            isThinking = false
                                            onToken("\n</think>\n")
                                        }
                                        receivedContentChars += txt.length
                                        onToken(txt)
                                    }
                                }
                            }
                        }
                        "message_delta" -> {
                            val sr = ev.optJSONObject("delta")?.optString("stop_reason", "").orEmpty()
                            if (sr == "max_tokens") finishReason = "length"
                            else if (sr.isNotBlank() && sr != "null") finishReason = sr
                        }
                    }
                }
                if (isThinking) {
                    onToken("\n</think>\n")
                }
            }

            val assembledNativeCalls = mutableListOf<AgentToolCall>()
            for (index in nativeToolNames.keys.sorted()) {
                val rawName = nativeToolNames[index]?.toString()?.trim().orEmpty()
                if (rawName.isBlank()) continue
                val normalizedName = rawName.lowercase(Locale.US)
                val toolName = when (normalizedName) {
                    "bash", "shell", "termux", "terminal", "exec" -> "run_termux"
                    else -> rawName
                }
                val argsStr = nativeToolArgs[index]?.toString()?.trim().orEmpty()
                val argsObj = try {
                    if (argsStr.isNotEmpty()) JSONObject(argsStr) else JSONObject()
                } catch (_: Exception) {
                    Log.w(TAG, "Anthropic tool '$rawName' returned invalid JSON arguments")
                    null
                }
                // Never execute a destructive tool with empty arguments after a
                // malformed stream. Let the normal recovery path handle it.
                if (argsObj == null) continue
                assembledNativeCalls.add(
                    AgentToolCall(
                        tool = toolName,
                        args = argsObj,
                        rawJson = argsStr.ifBlank { "{}" }
                    )
                )
            }
            if (assembledNativeCalls.isNotEmpty() && finishReason == null) {
                finishReason = "tool_use"
            }

            generatedTokenCount = StreamResultPolicy.normalizeGeneratedTokenCount(
                generatedTokenCount,
                receivedContentChars > 0 || receivedReasoningChars > 0 || nativeToolNames.isNotEmpty()
            )
            return StreamCompletionResult(
                finishReason = finishReason,
                nativeToolCalls = assembledNativeCalls,
                receivedContentChars = receivedContentChars,
                receivedReasoningChars = receivedReasoningChars,
                generatedTokenCount = generatedTokenCount
            )
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractCleanApiError(err: String): String {
        return try {
            val errJson = JSONObject(err)
            val errorObj = errJson.optJSONObject("error")
            errorObj?.optString("message")?.takeIf { it.isNotBlank() }
                ?: errJson.optString("message").takeIf { it.isNotBlank() }
                ?: errJson.optString("detail").takeIf { it.isNotBlank() }
                ?: err
        } catch (_: Exception) {
            err.take(400)
        }
    }

    private fun buildErrorTip(
        provider: LLMProviderType,
        model: String,
        responseCode: Int,
        cleanErr: String
    ): String {
        return when (responseCode) {
            401 -> "Неверный API-ключ для ${provider.displayName}. Проверьте ключ на ${provider.apiKeyUrlLabel}."
            402 -> "Недостаточно средств на балансе ${provider.displayName} (HTTP 402): $cleanErr"
            403 -> if ((provider == LLMProviderType.OPENCODE_ZEN || provider == LLMProviderType.OPENCODE_GO) && isFreeModel(provider, model)) {
                "Промо-модель '$model' заблокирована для вашего платного API-ключа OpenCode (HTTP 403). Выберите 'qwen3.6-plus', 'claude-3-7-sonnet' или 'gpt-4o'."
            } else {
                "Доступ отклонён ${provider.displayName} ($cleanErr). Проверьте ключ на ${provider.apiKeyUrlLabel}."
            }
            404 -> "Модель '$model' не найдена у ${provider.displayName}: $cleanErr"
            429 -> "Превышен лимит запросов ${provider.displayName}. Подождите немного или переключитесь на другого бесплатного провайдера."
            500, 502, 503, 504 -> "Сервер ${provider.displayName} временно перегружен (HTTP $responseCode). Повторите попытку."
            else -> cleanErr
        }
    }
}

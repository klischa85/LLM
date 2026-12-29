package com.klischa.llmnotes.web

import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

/** Parsed result of SUBMIT_CHECK_JS. */
internal data class DeepSeekSubmitState(
    val answers: Int,
    val busy: Boolean,
    val draftLen: Int,
    val lastLen: Int = 0,
    val sendReady: Boolean = false,
    val vis: String = "",
    val url: String = "",
    val textLen: Int = 0
)

/** Stable snapshot taken immediately after clicking submit. */
internal data class DeepSeekSendBaseline(
    val answersBefore: Int,
    val lastLenBefore: Int,
    val urlBefore: String
)

/** Parsed result of WAIT_PROBE_JS. */
internal data class DeepSeekWaitProbe(
    val text: String,
    val bodyLen: Int,
    val generating: Boolean
)

internal sealed interface DeepSeekSendProgress {
    data class Delivered(val evidence: String) : DeepSeekSendProgress
    data object Pending : DeepSeekSendProgress
}

/**
 * Pure, JVM-testable parts of the DeepSeek WebView controller.
 *
 * The WebView itself cannot run in a JVM unit test, but the fragile pieces that
 * caused a long series of regressions (JS escaping, JSON result decoding,
 * delivery detection and answer-stability logic) do not need Android at all.
 */
internal object DeepSeekWebLogic {
    const val POLL_INTERVAL_MS = 400L
    const val EVAL_TIMEOUT_MS = 12_000L
    const val STABLE_MS = 2_500L
    const val HARD_STABLE_MS = 6_000L
    const val ANSWER_TIMEOUT_MS = 180_000L
    const val SEND_TIMEOUT_MS = 60_000L
    const val DRAFT_CLEAR_GRACE_MS = 8_000L
    const val PAGE_READY_TEXT_LEN = 500

    private val INTERNAL_DOMAIN_SUFFIXES = listOf(
        ".deepseek.com",
        ".google.com",
        ".gstatic.com",
        ".cloudflare.com",
        ".awswaf.com"
    )
    private val INTERNAL_EXACT_HOSTS = setOf(
        "chat.deepseek.com",
        "google.com",
        "gstatic.com",
        "cloudflare.com",
        "awswaf.com"
    )

    /**
     * True only for exact vendor hosts or their real subdomains (leading dot).
     * Suffix comparisons must never accept lookalikes such as `evilgoogle.com`.
     */
    fun isInternalHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(Locale.US)?.trimEnd('.') ?: return false
        if (normalized.isEmpty()) return false
        if (normalized in INTERNAL_EXACT_HOSTS) return true
        return INTERNAL_DOMAIN_SUFFIXES.any { suffix -> normalized.endsWith(suffix) }
    }

    /**
     * `WebView.evaluateJavascript` returns a JSON-encoded value (a quoted JSON
     * string when JS returns JSON.stringify(...)). Decode it with the JSON
     * parser so quotes, backslashes and Unicode escapes are never mangled by
     * chained String.replace calls.
     */
    fun decodeEvaluatedString(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return try {
            when (val value = JSONTokener(trimmed).nextValue()) {
                is String -> value
                is Boolean, is Number -> value.toString()
                else -> trimmed
            }
        } catch (_: Exception) {
            trimmed.removeSurrounding("\"")
        }
    }

    fun parseSubmitState(raw: String?): DeepSeekSubmitState? {
        val decoded = decodeEvaluatedString(raw) ?: return null
        return try {
            val json = JSONObject(decoded)
            DeepSeekSubmitState(
                answers = json.optInt("answers"),
                busy = json.optBoolean("busy"),
                draftLen = json.optInt("draftLen"),
                lastLen = json.optInt("lastLen"),
                sendReady = json.optBoolean("sendReady"),
                vis = json.optString("vis"),
                url = json.optString("url"),
                textLen = json.optInt("textLen")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun parseWaitProbe(raw: String?): DeepSeekWaitProbe? {
        val decoded = decodeEvaluatedString(raw) ?: return null
        return try {
            val json = JSONObject(decoded)
            DeepSeekWaitProbe(
                text = json.optString("t"),
                bodyLen = json.optInt("len"),
                generating = json.optBoolean("gen")
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Embeds the prompt as a JSON string literal so quotes/newlines cannot break JS. */
    fun buildSeedPromptScript(template: String, prompt: String): String =
        template.trimIndent().replace("%s", JSONObject.quote(prompt))

    /**
     * Substitutes the two JSON-quoted strings in a single pass, so a literal
     * "__SENT__" inside the baseline answer (or "__BASE__" in the prompt) is
     * never substituted a second time.
     */
    fun buildWaitProbeScript(template: String, baseline: String, sentPrompt: String): String {
        val base = JSONObject.quote(baseline.take(400))
        val sent = JSONObject.quote(sentPrompt.take(400))
        return Regex("__BASE__|__SENT__").replace(template.trimIndent()) { match ->
            if (match.value == "__BASE__") base else sent
        }
    }

    /**
     * Checks delivery evidence for one poll after submit.
     *
     * DeepSeek virtualizes its message list, so the old `answers > before`
     * check could stay false (or even decrease) after a real delivery. Any of
     * the independent signals is sufficient.
     */
    fun sendProgress(
        before: DeepSeekSendBaseline,
        current: DeepSeekSubmitState,
        draftClearElapsedMs: Long?
    ): DeepSeekSendProgress {
        if (current.answers > before.answersBefore) {
            return DeepSeekSendProgress.Delivered("answers")
        }
        if (current.busy) {
            return DeepSeekSendProgress.Delivered("busy")
        }
        if (current.lastLen != before.lastLenBefore) {
            return DeepSeekSendProgress.Delivered("lastLen")
        }
        if (current.draftLen == 0) {
            if (before.urlBefore.isNotEmpty() && current.url != before.urlBefore) {
                return DeepSeekSendProgress.Delivered("url")
            }
            if (draftClearElapsedMs != null && draftClearElapsedMs > DRAFT_CLEAR_GRACE_MS) {
                return DeepSeekSendProgress.Delivered("draftClear")
            }
        }
        return DeepSeekSendProgress.Pending
    }

    /** Immediate rejection reasons after submitPrompt, or null to wait for delivery. */
    fun submitFailureReason(submitted: String): String? = when (submitted) {
        "", "no-button" -> "Кнопка отправки DeepSeek не найдена — страница не готова"
        "no-input" -> "Поле ввода DeepSeek не найдено на странице"
        "disabled" -> "Кнопка отправки DeepSeek заблокирована: текст не принят полем ввода"
        else -> null
    }

    fun sendFailureReason(submitted: String, sawDraftClear: Boolean): String = when {
        submitted == "enter" && !sawDraftClear ->
            "Enter не отправил сообщение: поле ввода не очистилось. " +
                "Откройте чат DeepSeek вручную и нажмите «Отправить»"
        sawDraftClear ->
            "Текст принят и поле очистилось, но ответ не начал генерироваться. " +
                "Проверьте VPN и вход в аккаунт."
        else ->
            "Кнопка отправки нажата, но поле ввода не очистилось — DeepSeek не принял запрос. " +
                "Проверьте VPN и вход в аккаунт."
    }
}

/**
 * State machine for `waitForAnswer`. Keeps the previous answer as a baseline,
 * accepts text from the DOM fallback, and exits after text stability even when
 * the site's Stop indicator is stuck on.
 */
internal class DeepSeekWaitTracker(
    private val baseline: String,
    private val stableMs: Long = DeepSeekWebLogic.STABLE_MS,
    private val hardStableMs: Long = DeepSeekWebLogic.HARD_STABLE_MS,
    private val bodyGrowthThreshold: Int = 120,
    private val onProgress: (String) -> Unit = {}
) {
    private var lastText = ""
    private var lastChangeAt = 0L
    private var sawAnyText = false
    private var baseBodyLen = 0
    private var grewAt = 0L

    var polls = 0
        private set
    var lastGenerating = false
        private set

    val currentText: String
        get() = lastText

    fun start(nowMs: Long) {
        lastText = ""
        lastChangeAt = nowMs
        sawAnyText = false
        baseBodyLen = 0
        grewAt = 0L
        polls = 0
        lastGenerating = false
    }

    /** Feeds one poll result and returns the answer as soon as it is complete. */
    fun onProbe(probe: DeepSeekWaitProbe?, nowMs: Long): String? {
        val current = probe?.text.orEmpty()
        if (probe != null && baseBodyLen <= 0) baseBodyLen = probe.bodyLen
        if (current != lastText) {
            lastText = current
            lastChangeAt = nowMs
            if (current.isNotBlank() && current != baseline) {
                sawAnyText = true
                onProgress(current)
            }
        }
        if (probe != null && baseBodyLen > 0 &&
            probe.bodyLen - baseBodyLen > bodyGrowthThreshold
        ) {
            if (grewAt == 0L) grewAt = nowMs
        } else {
            grewAt = 0L
        }
        val generating = probe?.generating ?: false
        lastGenerating = generating
        polls++
        val stableFor = nowMs - lastChangeAt
        val grewFor = if (grewAt > 0L) nowMs - grewAt else -1L

        if (!sawAnyText && grewFor >= stableMs && current.isNotBlank()) {
            sawAnyText = true
            lastChangeAt = nowMs
            onProgress(current)
        }
        // Hard stability fallback deliberately ignores `generating`: a stuck
        // Stop indicator used to keep the chat waiting until the global timeout.
        if (sawAnyText && stableFor >= hardStableMs) {
            return lastText
        }
        if (sawAnyText && stableFor >= stableMs) {
            if (generating) return null
            return lastText
        }
        return null
    }

    fun timeoutTail(): String? =
        lastText.takeIf { it.isNotBlank() && it != baseline }
}

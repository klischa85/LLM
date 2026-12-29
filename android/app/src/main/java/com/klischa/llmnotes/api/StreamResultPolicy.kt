package com.klischa.llmnotes.api

import org.json.JSONObject

/**
 * Pure stream-result normalization shared by the OpenAI-compatible and
 * Anthropic SSE parsers. Kept outside the HTTP code so regressions in usage
 * accounting and placeholder handling can be tested on the JVM.
 */
internal object StreamResultPolicy {

    /** Reads output usage without confusing it with prompt or total tokens. */
    fun outputTokenCount(usage: JSONObject?): Int? {
        if (usage == null) return null
        for (key in listOf("completion_tokens", "output_tokens")) {
            val value = usage.opt(key)
            if (value is Number) {
                val count = value.toLong()
                if (count in 0L..Int.MAX_VALUE.toLong()) return count.toInt()
            }
        }
        return null
    }

    /**
     * Anthropic sends an initial zero `output_tokens` placeholder in
     * `message_start`; only `message_delta` carries the final usage. Ignoring
     * message_start prevents a zero placeholder from overwriting real output.
     */
    fun anthropicUsagePayload(event: JSONObject): JSONObject? {
        return if (event.optString("type") == "message_delta") {
            event.optJSONObject("usage")
        } else {
            null
        }
    }

    /**
     * A zero provider count is only meaningful for an actually empty response.
     * Some gateways finish with usage={completion_tokens:0} after streaming
     * visible text; that placeholder must fall back to the text estimate.
     */
    fun normalizeGeneratedTokenCount(count: Int?, hasVisibleOutput: Boolean): Int? {
        if (count == 0 && hasVisibleOutput) return null
        return count
    }
}

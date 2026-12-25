package com.klischa.llmnotes.agent

/**
 * Context-aware agent step budget.
 *
 * A step includes a model turn and its tool observation. Keep a conservative
 * per-step allowance and reserve output space before calculating the limit.
 * The upper bound remains a safety guard even for very large context windows.
 */
object AgentStepLimit {
    const val MIN_STEPS = 3
    const val MAX_STEPS = 20
    const val TOKENS_PER_STEP = 1_024

    /**
     * Returns a bounded step count for the model context reported by its provider.
     * A non-positive context uses the conservative minimum rather than allowing
     * an unbounded agent loop.
     */
    fun forContext(contextWindowTokens: Int, reservedOutputTokens: Int = 0): Int {
        if (contextWindowTokens <= 0) return MIN_STEPS
        val usableTokens = (contextWindowTokens.toLong() - reservedOutputTokens.coerceAtLeast(0))
            .coerceAtLeast(0L)
        val contextSteps = (usableTokens / TOKENS_PER_STEP).coerceAtLeast(1L)
        return contextSteps.coerceIn(MIN_STEPS.toLong(), MAX_STEPS.toLong()).toInt()
    }
}

package com.klischa.llmnotes.agent

/**
 * Counter for generated output tokens.
 *
 * Provider usage and the native GGUF engine are preferred when they report an
 * exact count. This class is the fallback for transports which only expose text
 * chunks: it estimates from the cumulative UTF-16 length, so callback boundaries
 * do not affect the result. It is deliberately separate from ContextBuilder's
 * request/context estimates.
 */
class GeneratedTokenCounter(
    /**
     * Legacy opt-in mode for a transport which explicitly guarantees one token
     * per non-empty callback. Normal streaming transports must leave this false.
     */
    private val countCallbacks: Boolean = false
) {
    private var charCount = 0L
    private var tokens = 0
    private var exact = false

    val value: Int
        get() = tokens

    val isExact: Boolean
        get() = exact

    /** Adds a text chunk and returns the non-negative increase in the count. */
    fun add(piece: String): Int {
        if (piece.isEmpty() || exact) return 0
        if (countCallbacks) {
            val previous = tokens
            tokens = tokens.coerceAtMost(Int.MAX_VALUE - 1) + 1
            return tokens - previous
        }

        charCount += piece.length.toLong()
        val estimated = estimate(charCount)
        val previous = tokens
        tokens = estimated
        return (estimated - previous).coerceAtLeast(0)
    }

    /**
     * Reconciles the live estimate with a final count. The returned delta may be
     * negative when an exact provider count is lower than the live estimate.
     */
    fun reconcile(count: Int, isExact: Boolean): Int {
        val previous = tokens
        tokens = count.coerceAtLeast(0)
        exact = isExact
        return tokens - previous
    }

    companion object {
        private const val CHARS_PER_TOKEN = 4

        /** Estimate generated text without using the context-planning estimator. */
        fun estimate(charCount: Long): Int {
            if (charCount <= 0L) return 0
            val rounded = Math.round(charCount.toDouble() / CHARS_PER_TOKEN)
            return rounded
                .coerceAtLeast(1L)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        }

        fun estimate(text: String): Int = estimate(text.length.toLong())
    }
}

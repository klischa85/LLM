package com.klischa.llmnotes.agent

/**
 * Approximate token counter for streamed model output.
 *
 * A streaming callback is a text chunk, not necessarily one token. The counter
 * therefore uses the cumulative UTF-16 length of all accepted chunks and
 * returns only the increase since the previous callback. This makes the result
 * independent of how the provider splits the same text into chunks.
 */
class GeneratedTokenCounter {
    private var charCount = 0L
    private var tokens = 0

    val value: Int
        get() = tokens

    /** Adds a chunk and returns the number of newly estimated tokens. */
    fun add(piece: String): Int {
        if (piece.isEmpty()) return 0

        charCount += piece.length.toLong()
        // Keep a non-empty response at one token even when it is shorter than
        // the rounding threshold of the context estimator.
        val estimated = ContextBuilder.estimateTextTokens(charCount)
            .coerceAtLeast(1L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
        val previous = tokens
        tokens = estimated
        return (estimated - previous).coerceAtLeast(0)
    }
}

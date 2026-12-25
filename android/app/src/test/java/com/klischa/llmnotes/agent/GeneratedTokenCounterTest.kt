package com.klischa.llmnotes.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class GeneratedTokenCounterTest {

    @Test
    fun chunkBoundariesDoNotChangeTokenEstimate() {
        val text = "Hello, world! Это проверка счётчика токенов."
        val whole = GeneratedTokenCounter()
        whole.add(text)

        val chunked = GeneratedTokenCounter()
        listOf("Hel", "lo, ", "world!", " Это", " проверка", " счётчика", " токенов.")
            .forEach { chunked.add(it) }

        assertEquals(whole.value, chunked.value)
        assertEquals(
            ContextBuilder.estimateOpenCodeTextTokens(text).coerceAtLeast(1L).toInt(),
            chunked.value
        )
    }

    @Test
    fun smallCallbacksAreNotCountedAsOneTokenEach() {
        val counter = GeneratedTokenCounter()
        val added = listOf("a", "b", "c", "d", "e", "f", "g", "h")
            .sumOf { counter.add(it) }

        assertEquals(2, added)
        assertEquals(2, counter.value)
    }

    @Test
    fun emptyCallbacksDoNotIncreaseCounter() {
        val counter = GeneratedTokenCounter()

        assertEquals(0, counter.add(""))
        assertEquals(0, counter.value)
        assertEquals(1, counter.add("x"))
        assertEquals(1, counter.value)
    }
}

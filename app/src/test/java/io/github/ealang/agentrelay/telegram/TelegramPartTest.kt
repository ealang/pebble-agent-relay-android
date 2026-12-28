package io.github.ealang.agentrelay.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramPartTest {
    private fun split(text: String, signature: String = ""): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        while (true) {
            val part = checkNotNull(TelegramPart.next(text, start, signature))
            assertTrue(part.text.isNotBlank())
            assertTrue(part.text.codePointCount(0, part.text.length) <= 4096)
            assertEquals(part.text, part.text.toByteArray().decodeToString())
            parts += part.text
            val next = part.nextOffset ?: return parts
            assertTrue(next > start)
            start = next
        }
    }

    @Test
    fun `the limit includes the newline and signature`() {
        val body = "x".repeat(4090)
        assertEquals(listOf("$body\nhello"), split(body, "hello"))
        val parts = split(body, "longer")
        assertEquals(2, parts.size)
        assertEquals("$body\nlonger", parts.joinToString(""))
        assertTrue(parts.last().endsWith("\nlonger"))
        assertNull(TelegramPart.next("body", 0, "s".repeat(4095)))
    }

    @Test
    fun `prefer a nearby sentence then a word over cutting through a word`() {
        val sentence = "word ".repeat(700) + "end."
        val rest = "second sentence ".repeat(70).trim()
        assertEquals(listOf(sentence, rest), split("$sentence $rest"))
        val word = "x".repeat(4090)
        assertEquals(listOf(word, "another"), split("$word another"))
        assertEquals(listOf("  short  \nsig"), split("  short  ", "sig"))
    }

    @Test
    fun `hard cuts preserve every code point and allow exactly the limit`() {
        val full = "🌍".repeat(4096)
        assertEquals(listOf(full), split(full))
        assertEquals(listOf(full, full), split(full + full))
        val text = "a".repeat(4095) + full + "終".repeat(200)
        val parts = split(text)
        assertEquals(3, parts.size)
        assertEquals(text, parts.joinToString(""))
    }

    @Test
    fun `long separator runs cannot create whitespace only sends`() {
        assertEquals(listOf("first", "last\nsig"), split("first" + " ".repeat(18000) + "last", "sig"))
    }
}

package io.github.ealang.agentrelay.transcribe

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ResamplerTest {

    private fun pcm(vararg samples: Int): ByteArray =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            .apply { samples.forEach { putShort(it.toShort()) } }.array()

    private fun samples(pcm: ByteArray): List<Int> =
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            .let { buf -> List(buf.remaining()) { buf.get(it).toInt() } }

    @Test
    fun `three samples come out for every two that go in`() {
        // A ramp stays a ramp, at two thirds the step.
        val out = samples(Resampler().feed(pcm(0, 300, 600, 900, 1200)))
        assertEquals(listOf(0, 200, 400, 600, 800, 1000), out)
    }

    @Test
    fun `a second of audio becomes a second of audio`() {
        val out = Resampler().feed(ByteArray(32000))
        // All but the last pair, which waits for the sample after it.
        assertEquals(48000 - 6, out.size)
    }

    @Test
    fun `chunk boundaries do not change the result`() {
        val input = pcm(*IntArray(101) { (it * 37) % 2000 - 1000 })
        val whole = Resampler().feed(input)
        for (size in listOf(1, 3, 7, 64)) {
            val pieces = Resampler()
            val joined = input.asList().chunked(size)
                .map { pieces.feed(it.toByteArray()) }
                .fold(ByteArray(0)) { acc, part -> acc + part }
            assertArrayEquals("in chunks of $size", whole, joined)
        }
    }
}

package io.github.ealang.agentrelay.transcribe

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Turns the watch's 16 kHz audio into the 24 kHz the transcription service
 * takes, by linear interpolation: three samples out for every two in. Speech
 * recognition is not sensitive to the difference between this and a proper
 * filter. Fed in chunks of any size, odd byte counts included; what cannot be
 * converted yet is carried into the next call.
 */
internal class Resampler {

    private var carry = ByteArray(0)

    /** 16-bit little-endian mono PCM in, the same format out. */
    fun feed(pcm: ByteArray): ByteArray {
        val bytes = carry + pcm
        val samples = bytes.size / 2
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        // Each pair of inputs needs the sample after it to interpolate
        // towards, so the last pair (or odd sample) always waits.
        val pairs = if (samples >= 3) (samples - 1) / 2 else 0
        val out = ByteBuffer.allocate(pairs * 6).order(ByteOrder.LITTLE_ENDIAN)
        for (m in 0 until pairs) {
            val a = input.getShort(4 * m).toInt()
            val b = input.getShort(4 * m + 2).toInt()
            val c = input.getShort(4 * m + 4).toInt()
            out.putShort(a.toShort())
            out.putShort(((a + 2 * b) / 3).toShort())
            out.putShort(((2 * b + c) / 3).toShort())
        }
        carry = bytes.copyOfRange(pairs * 4, bytes.size)
        return out.array()
    }
}

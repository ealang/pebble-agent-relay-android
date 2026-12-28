package io.github.ealang.agentrelay.server

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Private scratch space, not a queue item. Keep the original microphone
 * samples even while live transcription works. The queue makes its own
 * synced copy on fallback; closing this object always discards the scratch.
 */
internal class WatchRecording(directory: File) : Closeable {
    private val file = File.createTempFile("watch-", ".wav", directory.apply { mkdirs() })
    private val output = try {
        RandomAccessFile(file, "rw")
    } catch (e: IOException) {
        file.delete()
        throw e
    }
    var bytes = 0L
        private set

    fun append(pcm: ByteArray) {
        // RIFF encodes the file size minus eight as an unsigned 32-bit integer.
        if (36 + bytes + pcm.size > 0xffff_ffffL) throw IOException("WAV too large")
        if (bytes == 0L) output.seek(HEADER_SIZE.toLong())
        output.write(pcm)
        bytes += pcm.size
    }

    /** Chunks may split a sample, but a submitted recording must not. */
    fun seal(): File? {
        if (bytes == 0L) return null
        if (bytes % 2 != 0L || output.length() != HEADER_SIZE + bytes) throw IOException("Incomplete audio")
        output.seek(0)
        output.write(header(bytes))
        output.close()
        return file
    }

    override fun close() {
        try {
            output.close()
        } finally {
            file.delete()
        }
    }

    companion object {
        const val BYTES_PER_SECOND = 32000
        const val HEADER_SIZE = 44

        fun header(bytes: Long): ByteArray = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt((36 + bytes).toInt())
            .put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16000).putInt(BYTES_PER_SECOND)
            .putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(bytes.toInt())
            .array()
    }
}

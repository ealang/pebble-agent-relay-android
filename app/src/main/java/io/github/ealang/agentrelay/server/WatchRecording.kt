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
    var bytes = 0
        private set

    fun append(pcm: ByteArray) {
        if (pcm.size > MAX_PCM_BYTES - bytes) throw TooLong()
        if (bytes == 0) output.seek(44)
        output.write(pcm)
        bytes += pcm.size
    }

    /** Chunks may split a sample, but a submitted recording must not. */
    fun seal(): File? {
        if (bytes == 0) return null
        if (bytes % 2 != 0 || output.length() != 44L + bytes) throw IOException("Incomplete audio")
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + bytes)
            .put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(16000).putInt(BYTES_PER_SECOND)
            .putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(bytes)
        output.seek(0)
        output.write(header.array())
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

    class TooLong : IOException()

    companion object {
        const val BYTES_PER_SECOND = 32000
        // Bound disk usage and leave room for the multipart file upload.
        const val MAX_PCM_BYTES = 24_000_000 // 12 min 30 s
    }
}

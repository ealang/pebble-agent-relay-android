package io.github.ealang.agentrelay.dump

import java.io.File
import java.io.OutputStream
import java.util.concurrent.Executor

/**
 * Opt-in, best-effort diagnostics, independent of the delivery queue. The
 * session changes on every opt-in or folder change: never export an earlier
 * recording just because collection was turned on while it awaited retry.
 */
class RecordingDumps(
    private val cache: File,
    private val session: () -> String?,
    private val executor: Executor,
    private val export: (Sample) -> Unit,
    private val log: (String) -> Unit,
) {
    class Sample(
        val sessionId: String,
        val name: String,
        val text: String,
        private val file: File,
        val wav: Boolean,
    ) {
        fun writeAudio(out: OutputStream) {
            file.inputStream().use { it.copyTo(out) }
        }
    }

    fun activeSession(): String? = session()

    private fun temp(): File {
        cache.mkdirs()
        return File.createTempFile("capture-", ".tmp", cache)
    }

    private fun failed() = log("Recording dump failed; check output folder and free space")

    private fun submit(file: File, sample: Sample) {
        try {
            executor.execute {
                try {
                    if (sample.sessionId == session()) {
                        export(sample)
                        log("Recording dump saved")
                    }
                } catch (_: Exception) {
                    failed()
                } finally {
                    file.delete()
                }
            }
        } catch (_: Exception) {
            file.delete()
            failed()
        }
    }

    fun index(id: String?, recordedAtMs: Long, audio: File, text: String, supplied: Boolean) {
        val source = if (supplied) "pebble" else "openai-file"
        save(id, "${recordedAtMs}_index_$source", audio, text, wav = false)
    }

    fun watch(id: String?, recordedAtMs: Long, audio: File, text: String, live: Boolean) {
        val source = if (live) "openai-live" else "openai-file"
        save(id, "${recordedAtMs}_pebble_$source", audio, text, wav = true)
    }

    // Neither live scratch files nor queue audio survive the handoff.
    // Stage a private copy for the asynchronous export, without re-encoding.
    private fun save(id: String?, name: String, audio: File, text: String, wav: Boolean) {
        if (id == null || id != session() || text.isBlank() || !audio.isFile) return
        var file: File? = null
        try {
            val copy = temp().also { file = it }
            audio.inputStream().use { input ->
                copy.outputStream().use { out -> check(input.copyTo(out) > 0) }
            }
            submit(copy, Sample(id, name, text, copy, wav))
        } catch (_: Exception) {
            file?.delete()
            failed()
        }
    }
}

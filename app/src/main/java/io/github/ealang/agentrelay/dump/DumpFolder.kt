package io.github.ealang.agentrelay.dump

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.edit
import io.github.ealang.agentrelay.log.DebugLog
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/** Opt-in capture to a user-selected folder. No broad storage permissions. */
class DumpFolder(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("recording-dumps", Context.MODE_PRIVATE)
    private val resolver = app.contentResolver

    val tree: Uri? get() = prefs.getString("tree", null)?.let(Uri::parse)
    private val session: String? get() = prefs.getString("session", null)
    val enabled: Boolean get() = session != null

    fun select(uri: Uri) {
        check(DocumentsContract.isTreeUri(uri))
        val old = tree
        resolver.takePersistableUriPermission(uri, MODES)
        // Changing the destination always requires explicitly enabling it.
        prefs.edit {
            putString("tree", uri.toString())
            remove("session")
        }
        if (old != null && old != uri) {
            runCatching { resolver.releasePersistableUriPermission(old, MODES) }
        }
    }

    fun setEnabled(on: Boolean) {
        prefs.edit {
            if (on && tree != null) putString("session", UUID.randomUUID().toString())
            else remove("session")
        }
    }

    fun create(log: DebugLog): RecordingDumps {
        val cache = File(app.cacheDir, "recording-dumps")
        // The executor outlives service restarts. Clean orphaned temp files
        // only once per process, before the first capture can begin.
        if (initialized.compareAndSet(false, true)) cache.deleteRecursively()
        return RecordingDumps(cache, { session }, writer, ::export, { log.record(it) })
    }

    private fun export(sample: RecordingDumps.Sample) {
        val uri = checkNotNull(tree)
        // Bind to this tree before checking consent. Never redirect a pending
        // export if the user switches folders during the background handoff.
        check(session == sample.sessionId)
        val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        val dir = checkNotNull(
            DocumentsContract.createDocument(resolver, root, DocumentsContract.Document.MIME_TYPE_DIR, sample.name),
        )
        try {
            val mime = if (sample.wav) "audio/wav" else "audio/mp4"
            val name = if (sample.wav) "recording.wav" else "recording.m4a"
            val audio = checkNotNull(DocumentsContract.createDocument(resolver, dir, mime, name))
            checkNotNull(resolver.openOutputStream(audio)).use(sample::writeAudio)
            check(session == sample.sessionId)
            val text = checkNotNull(DocumentsContract.createDocument(resolver, dir, "text/plain", "transcript.txt"))
            checkNotNull(resolver.openOutputStream(text)).use { it.write(sample.text.toByteArray()) }
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, dir) }
            throw e
        }
    }

    companion object {
        private const val MODES = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        private val writer = Executors.newSingleThreadExecutor()
        private val initialized = java.util.concurrent.atomic.AtomicBoolean()
    }
}

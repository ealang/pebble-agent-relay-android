package io.github.ealang.agentrelay.pipeline

import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * The queue is the filesystem; this class is its accessor layer, and the
 * only code allowed to touch `files/message-queue/`. It keeps no in-memory
 * cache — every answer is read from disk, so it can never fall out of sync
 * and never needs invalidating. Threading is single-writer: any thread may
 * [enqueue] (the meta file appearing is the handover) and any thread may
 * read; everything else is called from the worker's thread only.
 *
 * Takes a plain root directory rather than a Context so it can be exercised
 * on the JVM against a temp dir.
 */
class MessageStore(root: File) {

    private val queueDir = File(root, "message-queue")
    private val failedDir = File(queueDir, "failed")
    private val seenDir = File(queueDir, "seen")
    private val seq: AtomicInteger

    init {
        queueDir.mkdirs()
        failedDir.mkdirs()
        seenDir.mkdirs()

        // Re-seed the sequence from the largest existing name so a restart
        // cannot mint a name that sorts before items already queued.
        seq = AtomicInteger(
            (dirs(queueDir) + dirs(failedDir))
                .maxOfOrNull { it.name.substringAfterLast('-').toIntOrNull() ?: 0 }
                ?: 0,
        )
    }

    /** One queued message. State is derived from which files exist, fresh per call. */
    inner class Item internal constructor(internal val dir: File) {
        val name: String get() = dir.name

        val meta: Meta by lazy {
            Meta.fromJson(JSONObject(File(dir, META).readText()))
        }

        internal val recording: File get() = recordingFile(dir, meta)

        /** Checkpoints are independent: transcription output and Telegram handoff. */
        fun hasProcessorState(processor: String): Boolean = File(dir, "$processor.json").exists()

        fun processorState(processor: String): JSONObject? =
            File(dir, "$processor.json").takeIf { it.exists() }
                ?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
    }

    // ------------------------------ enqueue ------------------------------

    fun enqueue(meta: Meta, recording: File? = null): Item = admit(meta, recording, null)

    /**
     * Serialize admission through publication: a concurrent resend must not get
     * a successful ack if the first request is still copying (and might fail).
     * An old empty receipt is committed. New receipts name the item: if its
     * admission file still exists, the process died before publishing it.
     */
    @Synchronized
    fun enqueueOnce(meta: Meta, recording: File? = null): Item? {
        val marker = File(seenDir, receiptName(meta, recording))
        if (marker.exists()) {
            val name = marker.readText()
            if (name.isEmpty() || !File(File(queueDir, name), ADMISSION).exists()) return null
        }
        return admit(meta, recording, marker)
    }

    /** Sync the private copy and receipt before making meta visible to the worker. */
    private fun admit(meta: Meta, recording: File?, marker: File?): Item {
        val home = File(queueDir, newName(meta.receivedAtMs))
        if (!home.mkdirs()) throw IOException("could not create queue item")
        val item = Item(home)
        try {
            if (recording != null) {
                FileOutputStream(recordingFile(home, meta)).use { out ->
                    val size = recording.inputStream().use { it.copyTo(out) }
                    if (size == 0L || size != recording.length()) throw IOException("incomplete recording")
                    out.fd.sync()
                }
            }
            val admission = File(home, ADMISSION)
            val queued = meta.copy(recordingOnly = recording != null)
            writeSynced(admission, queued.toJson().toString().toByteArray())
            if (marker != null) writeSynced(marker, home.name.toByteArray())
            if (!admission.renameTo(File(home, META))) throw IOException("could not publish queue item")
            return item
        } catch (e: IOException) {
            marker?.delete()
            home.deleteRecursively()
            throw e
        }
    }

    private fun receiptName(meta: Meta, recording: File?): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val caller = (meta.client ?: "unknown").replace(Regex("[^A-Za-z0-9_-]"), "_").take(64)
        val prefix = when {
            meta.deliveryId != null -> {
                // A retry can re-encode the same audio to different M4A bytes.
                hash.update(meta.deliveryId.toByteArray())
                "delivery"
            }
            recording != null -> {
                recording.forEachBlock { bytes, count -> hash.update(bytes, 0, count) }
                "audio-$caller-" + meta.recordedAtMs
            }
            else -> {
                hash.update(meta.text.toByteArray())
                "$caller-" + meta.recordedAtMs
            }
        }
        val digest = hash.digest().take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "$prefix-$digest"
    }

    // ------------------------------ reads ------------------------------

    /** Every queued item, oldest first — names are UTC stamps, so sorted = FIFO. */
    fun pending(): List<Item> = itemDirs(queueDir).sortedBy { it.name }.map { Item(it) }

    fun failed(): List<Item> = itemDirs(failedDir).sortedBy { it.name }.map { Item(it) }

    // ------------------------- steps (worker only) -------------------------

    /**
     * Housekeeping, and the only place any of it happens. Drops item
     * directories that never got their meta — an enqueue cut short by a
     * process death — and receipt markers past their use. Both only once
     * they are older than [RETENTION_MS], so an enqueue in flight on another
     * thread can never be mistaken for a leftover.
     */
    fun sweep(now: Long = System.currentTimeMillis()) {
        (dirs(queueDir) + dirs(failedDir))
            .filter { !File(it, META).exists() && now - it.lastModified() > RETENTION_MS }
            .forEach { it.deleteRecursively() }
        seenDir.listFiles()?.forEach {
            if (now - it.lastModified() > RETENTION_MS) it.delete()
        }
    }

    @Throws(IOException::class)
    fun writeProcessorState(item: Item, processor: String, state: JSONObject) =
        writeSynced(File(item.dir, "$processor.json"), state.toString(2).toByteArray())

    /** Called only after transcription.json is durable, including on recovery. */
    fun releaseRecording(item: Item) {
        if (item.recording.exists() && !item.recording.delete()) {
            Log.w(TAG, "Could not remove transcribed recording")
        }
    }

    /** The item is delivered; forget it. */
    fun complete(item: Item) {
        if (!item.dir.deleteRecursively()) {
            Log.w(TAG, "Could not delete completed item ${item.name}")
        }
    }

    /**
     * Permanent failure: park the item, whole, where Retry can reach it.
     * The reason is not kept here; the activity log's "failed" line has it.
     */
    fun fail(item: Item) {
        if (!item.dir.renameTo(File(failedDir, item.name))) {
            Log.w(TAG, "Could not move ${item.name} to failed/")
        }
    }

    /**
     * Back into the queue under a fresh name — fresh so it sorts last:
     * retrying an old failure must not block today's traffic behind it.
     */
    fun retry(item: Item) {
        if (!item.dir.renameTo(File(queueDir, newName(System.currentTimeMillis())))) {
            Log.w(TAG, "Could not requeue ${item.name}")
        }
    }

    fun discard(item: Item) {
        if (!item.dir.deleteRecursively()) {
            Log.w(TAG, "Could not discard ${item.name}")
        }
    }

    // ------------------------------ internals ------------------------------

    /** Committed items: a directory is one only once its meta is in place. */
    private fun itemDirs(parent: File): List<File> =
        dirs(parent).filter { File(it, META).exists() }

    private fun dirs(parent: File): List<File> =
        parent.listFiles()?.filter {
            it.isDirectory && it.name != "failed" && it.name != "seen"
        } ?: emptyList()

    private fun newName(atMs: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(atMs))
        return "%s-%03d".format(Locale.US, stamp, seq.incrementAndGet())
    }

    /**
     * Write + fsync into a side file, then rename it into place: "written"
     * means on flash, and a reader sees the whole file or no file.
     */
    @Throws(IOException::class)
    private fun writeSynced(file: File, bytes: ByteArray) {
        val part = File(file.path + ".part")
        FileOutputStream(part).use {
            it.write(bytes)
            it.fd.sync()
        }
        if (!part.renameTo(file)) throw IOException("could not commit $file")
    }

    companion object {
        private const val TAG = "agent-relay"

        /**
         * How old a receipt or an uncommitted item must be before [sweep]
         * takes it. The watch retries within seconds or minutes, and an
         * enqueue takes milliseconds; a day is generous for both.
         */
        private const val RETENTION_MS = 24L * 60 * 60 * 1000
        private fun recordingFile(home: File, meta: Meta) =
            File(home, if (meta.watchAudio) "recording.wav" else "recording.m4a")

        private const val ADMISSION = "admission"
        private const val META = "meta.json"
    }
}

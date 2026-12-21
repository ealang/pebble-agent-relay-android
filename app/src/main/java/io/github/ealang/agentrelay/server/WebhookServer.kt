package io.github.ealang.agentrelay.server

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import io.github.ealang.agentrelay.dump.RecordingDumps
import io.github.ealang.agentrelay.pipeline.Meta
import io.github.ealang.agentrelay.transcribe.Transcriber
import java.io.ByteArrayInputStream
import java.io.File
import org.json.JSONObject

/**
 * The webhook receiver, this app's only listener. Its callers are on this
 * same phone, so it listens on loopback only. For a webhook its whole job is
 * to get the message onto flash and answer fast: 200 means "durably queued",
 * never "delivered".
 *
 * The same listener upgrades [STREAM_PATH] to a WebSocket for the watchapp's
 * audio stream; see [StreamSocket].
 *
 * The token is a nice-to-have on top of loopback isolation, not the primary
 * defence — but it keeps any other local app from posting into the chat.
 */
class WebhookServer(
    /** Read from config at service start; changing it restarts the service. */
    port: Int,
    private val token: String,
    private val watchScratch: File,
    onDied: () -> Unit,
    /** One line per request/incident, for the app-wide debug log. */
    private val log: (String) -> Unit,
    /**
     * Durably admit one message — the orchestrator's `store.enqueue` +
     * `worker.wake()`, handed in as a lambda so the server knows nothing
     * about the pipeline. Throwing means "could not queue", answered with a
     * 500 so the sender retries. A finished audio stream is admitted the
     * same way. Return false when a retry was already admitted.
     */
    private val enqueue: (Meta, File?) -> Boolean,
    private val dumps: RecordingDumps? = null,
    /**
     * Starts transcribing one audio stream, or returns null when no
     * transcription is set up. Asked per stream, so a key saved while the
     * server is up applies to the next recording.
     */
    private val transcribe: (Transcriber.Listener) -> Transcriber? = { null },
) : NanoWSD(BIND, port) {

    init {
        serverSocketFactory = ServerSocketFactory { ResilientServerSocket(onDied, log) }
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket =
        StreamSocket(handshake, token, log, transcribe, dumps, watchScratch, enqueue)

    final override fun serve(session: IHTTPSession): Response {
        // A browser-style client cannot put a header on a WebSocket, so the
        // stream authenticates in its first message instead; see StreamSocket.
        if (isWebsocketRequested(session) && path(session) == STREAM_PATH) {
            log("${session.method} ${session.uri} → WebSocket")
            return super.serve(session)
        }
        val response = handle(session)
        // One line per request, with the reason when it was turned away:
        // a wrong token, a missing payload and a mistyped path are
        // the usual setup mistakes, and the debug log is where they show.
        val why = (response as? Rejection)?.why
        log("${session.method} ${session.uri} → ${response.status.description}" +
            (why?.let { " — $it" } ?: ""))
        return response
    }

    private fun handle(session: IHTTPSession): Response {
        val uri = path(session)

        // Unknown paths 404 before auth is checked — a probe of the wrong
        // port learns "not here" rather than "token needed". There is no
        // unauthenticated endpoint at all.
        if (uri != PATH) {
            return reject(Response.Status.NOT_FOUND, "Not found: $uri", "no such path")
        }

        val header = session.headers["authorization"] // NanoHTTPD lowercases names
        if (header == null) {
            return reject(Response.Status.UNAUTHORIZED, "Unauthorized", "no Authorization header")
        }
        if (!constantTimeEquals(header, "Bearer $token")) {
            Log.w(TAG, "Rejected an unauthorized request from ${session.remoteIpAddress}")
            return reject(Response.Status.UNAUTHORIZED, "Unauthorized", "wrong token")
        }

        return webhook(session)
    }

    private fun path(session: IHTTPSession): String = session.uri.trimEnd('/').ifEmpty { "/" }

    private fun webhook(session: IHTTPSession): Response {
        if (session.method != Method.POST) {
            return reject(Response.Status.METHOD_NOT_ALLOWED, "POST only")
        }

        val length = session.headers["content-length"]?.toLongOrNull() ?: 0
        if (length > MAX_BODY_BYTES) {
            return reject(Response.Status.PAYLOAD_TOO_LARGE, "body too large")
        }

        val sessionId = dumps?.activeSession()
        // Only NanoHTTPD's temp paths are trusted; never open a form value
        // or the supplied filename. The store must copy before we return.
        val files = HashMap<String, String>()
        try {
            session.parseBody(files)
        } catch (e: Exception) {
            Log.w(TAG, "Unreadable webhook body", e)
            return reject(Response.Status.BAD_REQUEST, "unreadable body")
        }

        val text = session.parameters["transcription"]?.firstOrNull()?.trim()
        // With "Both", use the supplied text; only an opted-in local dump
        // needs the attachment. Never send it to the file transcriber.
        val audio = files["audio"]?.let { File(it) }?.takeIf { it.isFile && it.length() > 0 }
        val expectedSize = session.headers["x-audio-size"]?.toLongOrNull()
        val complete = audio != null && (expectedSize == null || audio.length() == expectedSize)
        val recording = if (text.isNullOrBlank()) {
            if (audio == null) return reject(Response.Status.BAD_REQUEST, "no transcription or recording present")
            if (!complete) return reject(Response.Status.BAD_REQUEST, "recording size mismatch")
            audio
        } else null

        val meta = Meta(
            text = text.orEmpty(),
            dumpSession = if (recording != null) sessionId else null,
            deliveryId = session.headers["x-index-delivery"]?.trim()?.ifEmpty { null },
            // An ISO-8601 instant ("2026-08-31T22:14:03Z"); epoch
            // milliseconds are accepted too for hand-rolled senders.
            recordedAtMs = session.parameters["recordedAt"]?.firstOrNull()?.trim()?.let { raw ->
                raw.toLongOrNull()
                    ?: runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrNull()
            } ?: 0,
            client = session.parameters["client"]?.firstOrNull(),
            receivedAtMs = System.currentTimeMillis(),
        )

        return try {
            val admitted = enqueue(meta, recording)
            if (admitted && recording == null && complete) {
                dumps?.index(
                    sessionId, meta.recordedAtMs.takeIf { it > 0 } ?: meta.receivedAtMs,
                    audio, meta.text, supplied = true,
                )
            }
            json(Response.Status.OK, JSONObject().put("status", "queued"))
        } catch (e: Exception) {
            Log.e(TAG, "Could not enqueue a webhook message", e)
            reject(Response.Status.INTERNAL_ERROR, "could not queue the message")
        }
    }

    private fun json(status: Response.Status, body: JSONObject): Response =
        newFixedLengthResponse(status, "application/json", body.toString())

    /**
     * An error reply that also carries, for the log only, why it was sent.
     * [error] goes to the sender as `{"error": …}`; [why] defaults to it,
     * and differs where the log can afford to be plainer than the reply
     * (the 401 says "Unauthorized" to the wire, "wrong token" to the log).
     */
    private fun reject(status: Response.Status, error: String, why: String = error): Response {
        val bytes = JSONObject().put("error", error).toString().toByteArray(Charsets.UTF_8)
        return Rejection(status, bytes, why)
    }

    private class Rejection(status: Response.Status, body: ByteArray, val why: String) :
        Response(status, "application/json", ByteArrayInputStream(body), body.size.toLong())

    companion object {
        private const val TAG = "agent-relay"
        /** Matches the Pebble app's own naming for this feature ("Index"). */
        const val PATH = "/index"

        /**
         * Hardcoded to loopback: the caller is on this same phone, so the
         * listener needs no route from anywhere else. A message inbox open
         * to the network is exactly the mistake this removes; no other bind
         * address will ever be supported.
         */
        const val BIND = "127.0.0.1"

        /** The watchapp's audio stream: a WebSocket upgrade on the same port. */
        const val STREAM_PATH = "/stream"

        /** Reject request bodies past this; the watch sends ~100 KB. */
        const val MAX_BODY_BYTES = 25L * 1024 * 1024
    }
}

/**
 * Compares without an early return, so the time taken doesn't reveal how
 * many leading characters of a guess were right.
 */
internal fun constantTimeEquals(a: String, b: String): Boolean {
    val x = a.toByteArray()
    val y = b.toByteArray()
    if (x.size != y.size) return false
    var diff = 0
    for (i in x.indices) {
        diff = diff or (x[i].toInt() xor y[i].toInt())
    }
    return diff == 0
}

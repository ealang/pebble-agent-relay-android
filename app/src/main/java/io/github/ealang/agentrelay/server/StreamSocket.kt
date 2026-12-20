package io.github.ealang.agentrelay.server

import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocketFrame
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
import io.github.ealang.agentrelay.pipeline.Meta
import io.github.ealang.agentrelay.transcribe.Transcriber
import java.io.IOException
import java.util.Base64
import org.json.JSONObject

/**
 * One dictation from the watch, as a WebSocket: the connection is the
 * session, and everything about it lives in memory here until it closes.
 *
 * The watchapp's phone-side JavaScript is the client. Every frame is a JSON
 * text message with a `type`:
 *
 * | from   | type     | fields  | meaning                                          |
 * |--------|----------|---------|--------------------------------------------------|
 * | client | `hello`  | `token` | must come first; the webhook's bearer token      |
 * | server | `ready`  |         | the token was right; audio may follow            |
 * | client | `audio`  | `data`  | base64 of 16 kHz mono 16-bit little-endian PCM   |
 * | client | `ping`   |         | keeps the socket inside the listener's read timeout |
 * | server | `delta`  | `text`  | append this piece to the live preview            |
 * | client | `end`    |         | the recording is over, and is to be sent         |
 * | server | `done`   | `heard` | true if a message was queued; the server then closes |
 * | client | `cancel` |         | discard the recording; nothing is sent           |
 * | server | `error`  | `message` | what went wrong; the server then closes        |
 *
 * Both `hello` and `ready` carry `version: 2`. Earlier builds used whole
 * transcripts for both live updates and the final reply.
 *
 * The microphone stream on the watch can stop and start again within one
 * recording (a notification takes the screen), so audio simply resumes on
 * the same connection.
 *
 * The audio goes to a [Transcriber] as it arrives, and what the transcriber
 * reports goes back to the client. After `end` the client keeps pinging
 * until `done` comes, which is when the final transcript has arrived.
 *
 * `end` is also the user's confirmation: the final transcript goes on the
 * delivery queue here, and `done` means what the webhook's 200 means, durably
 * queued. A recording with no speech in it queues nothing and still ends in
 * `done`, with `heard: false`. `cancel` at any point before `done` discards
 * the recording.
 *
 * The audio itself is never kept: it passes through to the transcriber and
 * is gone with the connection.
 */
internal class StreamSocket(
    handshake: IHTTPSession,
    private val token: String,
    private val log: (String) -> Unit,
    /** Starts a transcriber, or returns null when none is set up. */
    private val transcribe: (Transcriber.Listener) -> Transcriber?,
    /** Durably queues the finished transcript; throws when it cannot. */
    private val enqueue: (Meta) -> Unit,
) : NanoWSD.WebSocket(handshake), Transcriber.Listener {

    private var transcriber: Transcriber? = null
    private var bytes = 0L
    private var startedAtMs = 0L

    /** How the session ended, for the log; null while it is still going. */
    @Volatile
    private var outcome: String? = null

    override fun onOpen() {
        log("stream opened")
    }

    override fun onMessage(message: WebSocketFrame) {
        val json = try {
            JSONObject(message.textPayload)
        } catch (e: Exception) {
            return fail("unreadable message")
        }
        val type = json.optString("type")
        if (transcriber == null) {
            if (type != "hello" || !constantTimeEquals(json.optString("token"), token)) {
                return fail(if (type == "hello") "wrong token" else "hello expected first")
            }
            if (json.optInt("version") != VERSION) return fail("Update the watchapp")
            transcriber = transcribe(this) ?: return fail("No OpenAI key set in the app")
            startedAtMs = System.currentTimeMillis()
            reply(JSONObject().put("type", "ready").put("version", VERSION))
            return
        }
        when (type) {
            "audio" -> audio(json.optString("data"))
            "ping" -> Unit
            "end" -> transcriber?.finish()
            "cancel" -> {
                synchronized(this) {
                    if (outcome == null) outcome = "cancelled"
                }
                transcriber?.cancel()
                finish("cancelled", CloseCode.NormalClosure)
            }
            else -> fail("unknown message type")
        }
    }

    private fun audio(base64: String) {
        val pcm = try {
            Base64.getDecoder().decode(base64)
        } catch (e: IllegalArgumentException) {
            return fail("audio is not base64")
        }
        bytes += pcm.size
        transcriber?.audio(pcm)
    }

    // --- From the transcriber, on its own threads --------------------------

    override fun onDelta(text: String) {
        if (outcome == null) reply(JSONObject().put("type", "delta").put("text", text))
    }

    override fun onDone(text: String) {
        val final = text.trim()
        // Synchronized with cancel, so a recording is never both.
        synchronized(this) {
            if (outcome != null) return
            if (final.isNotEmpty()) {
                try {
                    enqueue(Meta(final, startedAtMs, CLIENT_NAME, System.currentTimeMillis()))
                } catch (e: Exception) {
                    return fail("Could not queue the message")
                }
            }
            outcome = if (final.isEmpty()) "done, no speech" else "queued, ${final.length} characters"
        }
        reply(JSONObject().put("type", "done").put("heard", final.isNotEmpty()))
        finish("done", CloseCode.NormalClosure)
    }

    override fun onError(message: String) = fail(message)

    // -----------------------------------------------------------------------

    private fun fail(why: String) {
        transcriber?.cancel()
        reply(JSONObject().put("type", "error").put("message", why))
        finish("failed — $why", CloseCode.PolicyViolation)
    }

    private fun finish(how: String, code: CloseCode) {
        if (outcome == null) outcome = how
        try {
            close(code, how.take(MAX_CLOSE_REASON), false)
        } catch (e: IOException) {
            // Already closed.
        }
    }

    /** Synchronized: the transcriber replies from threads of its own. */
    @Synchronized
    private fun reply(json: JSONObject) {
        try {
            send(json.toString())
        } catch (e: IOException) {
            // The client has gone; onClose says so.
        }
    }

    override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
        // Covers the client vanishing mid-recording; a no-op otherwise.
        transcriber?.cancel()
        val tenths = bytes / (BYTES_PER_SECOND / 10)
        log("stream closed — ${outcome ?: "abandoned"}, ${tenths / 10}.${tenths % 10} s of audio")
    }

    override fun onPong(pong: WebSocketFrame) = Unit

    override fun onException(exception: IOException) {
        // A read timeout or a reset: NanoWSD closes the socket and onClose
        // records it.
    }

    companion object {
        private const val VERSION = 2

        /** What a streamed recording reports as [Meta.client]. */
        const val CLIENT_NAME = "pebble-watch"

        /** 16 kHz, 16-bit, mono. */
        private const val BYTES_PER_SECOND = 32000

        /** A close frame's reason is capped at 123 bytes. */
        private const val MAX_CLOSE_REASON = 60
    }
}

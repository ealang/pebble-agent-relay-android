package io.github.ealang.agentrelay.server

import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocketFrame
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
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
 * | server | `text`   | `text`  | everything heard so far, replacing the last one  |
 * | client | `end`    |         | the recording is over                            |
 * | server | `done`   | `text`  | the final text; the server then closes           |
 * | client | `cancel` |         | discard the recording                            |
 * | server | `error`  | `message` | what went wrong; the server then closes        |
 *
 * The microphone stream on the watch can stop and start again within one
 * recording (a notification takes the screen), so audio simply resumes on
 * the same connection.
 *
 * For now nothing is transcribed: the text sent back is a count of the audio
 * that arrived, which is enough to prove the path in both directions.
 */
internal class StreamSocket(
    handshake: IHTTPSession,
    private val token: String,
    private val log: (String) -> Unit,
) : NanoWSD.WebSocket(handshake) {

    private var authenticated = false
    private var chunks = 0
    private var bytes = 0L
    private var lastReportBytes = 0L
    private var finished = false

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
        if (!authenticated) {
            if (type != "hello" || !constantTimeEquals(json.optString("token"), token)) {
                return fail(if (type == "hello") "wrong token" else "hello expected first")
            }
            authenticated = true
            reply(JSONObject().put("type", "ready"))
            return
        }
        when (type) {
            "audio" -> audio(json.optString("data"))
            "ping" -> Unit
            "end" -> {
                finished = true
                reply(JSONObject().put("type", "done").put("text", summary()))
                closeQuietly(CloseCode.NormalClosure, "done")
            }
            "cancel" -> {
                finished = true
                closeQuietly(CloseCode.NormalClosure, "cancelled")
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
        chunks++
        bytes += pcm.size
        if (bytes - lastReportBytes >= REPORT_EVERY_BYTES) {
            lastReportBytes = bytes
            reply(JSONObject().put("type", "text").put("text", summary()))
        }
    }

    private fun summary(): String {
        val tenths = bytes / (BYTES_PER_SECOND / 10)
        return "Phone heard ${tenths / 10}.${tenths % 10} s in $chunks chunks"
    }

    private fun fail(why: String) {
        log("stream refused — $why")
        reply(JSONObject().put("type", "error").put("message", why))
        closeQuietly(CloseCode.PolicyViolation, why)
    }

    private fun reply(json: JSONObject) {
        try {
            send(json.toString())
        } catch (e: IOException) {
            // The client has gone; onClose says so.
        }
    }

    private fun closeQuietly(code: CloseCode, reason: String) {
        try {
            close(code, reason, false)
        } catch (e: IOException) {
            // Already closed.
        }
    }

    override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
        log("stream closed — ${summary()}" + if (finished) "" else ", not finished")
    }

    override fun onPong(pong: WebSocketFrame) = Unit

    override fun onException(exception: IOException) {
        // A read timeout or a reset: NanoWSD closes the socket and onClose
        // records it.
    }

    companion object {
        /** 16 kHz, 16-bit, mono. */
        private const val BYTES_PER_SECOND = 32000

        /** How much audio arrives between `text` messages. */
        private const val REPORT_EVERY_BYTES = BYTES_PER_SECOND / 2
    }
}

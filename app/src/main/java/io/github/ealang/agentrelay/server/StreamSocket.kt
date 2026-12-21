package io.github.ealang.agentrelay.server

import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocketFrame
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
import io.github.ealang.agentrelay.dump.RecordingDumps
import io.github.ealang.agentrelay.pipeline.Meta
import io.github.ealang.agentrelay.transcribe.Transcriber
import java.io.File
import java.io.IOException
import java.util.Base64
import org.json.JSONObject

/**
 * A v2 WebSocket is one recording. hello(token, version) -> ready(version);
 * the client streams audio(data: base64 PCM16LE, 16 kHz mono) and pings.
 * delta(text) is a preview only. A single transcription_unavailable stops
 * previews, NOT recording; v2 clients that ignore it can still send.
 *
 * Only end confirms submission. done(heard) means a durable admission, or
 * heard=false for no speech. deferred=true means the full recording was
 * accepted instead of text; speech has not been determined yet. cancel
 * discards uncommitted work. error(message) is terminal.
 *
 * Socket input and transcriber callbacks run on different threads. Serialize
 * transitions, including the final queue admission: timeout, late callbacks,
 * cancel and disconnect must never publish a second item.
 */
internal class StreamSocket(
    handshake: IHTTPSession,
    private val token: String,
    private val log: (String) -> Unit,
    private val transcribe: (Transcriber.Listener) -> Transcriber?,
    private val dumps: RecordingDumps?,
    private val watchScratch: File,
    private val enqueue: (Meta, File?) -> Boolean,
) : NanoWSD.WebSocket(handshake), Transcriber.Listener {

    private enum class Phase { NEW, RECORDING, FINISHING, CLOSED }

    private var phase = Phase.NEW
    private var unavailable = false
    private var transcriber: Transcriber? = null
    private var recording: WatchRecording? = null
    private var finishedAudio: File? = null
    private var exceedsFileLimit = false
    private var startedAtMs = 0L
    private var dumpSession: String? = null
    private var outcome = "abandoned"

    override fun onOpen() {
        log("stream opened")
    }

    @Synchronized
    override fun onMessage(message: WebSocketFrame) {
        if (phase == Phase.CLOSED) return
        val json = try {
            JSONObject(message.textPayload)
        } catch (_: Exception) {
            return fail("unreadable message")
        }
        val type = json.optString("type")
        if (phase == Phase.NEW) {
            if (type != "hello" || !constantTimeEquals(json.optString("token"), token)) {
                return fail(if (type == "hello") "wrong token" else "hello expected first")
            }
            if (json.optInt("version") != VERSION) return fail("Update the watchapp")
            return start()
        }
        when (type) {
            "ping" -> Unit
            "cancel" -> finish("cancelled", CloseCode.NormalClosure)
            "audio" -> if (phase == Phase.RECORDING) audio(json.optString("data"))
            "end" -> if (phase == Phase.RECORDING) submit()
            else -> fail("unknown message type")
        }
    }

    private fun start() {
        startedAtMs = System.currentTimeMillis()
        dumpSession = dumps?.activeSession()
        recording = try {
            WatchRecording(watchScratch)
        } catch (_: IOException) {
            return fail("Cannot save audio on the phone")
        }
        transcriber = try {
            transcribe(this) ?: return fail("No OpenAI key set in the app")
        } catch (_: IllegalArgumentException) {
            return fail("Check OpenAI settings in the app")
        }
        phase = Phase.RECORDING
        reply(JSONObject().put("type", "ready").put("version", VERSION))
        // The factory can report a connection failure even before returning.
        if (unavailable) notifyUnavailable()
    }

    private fun audio(base64: String) {
        val pcm = try {
            Base64.getDecoder().decode(base64)
        } catch (_: IllegalArgumentException) {
            return fail("audio is not base64")
        }
        try {
            if (!exceedsFileLimit) recording!!.append(pcm)
        } catch (_: WatchRecording.TooLong) {
            // Never upload a prefix. A healthy live session can still finish.
            exceedsFileLimit = true
            if (unavailable) return fail(TOO_LONG)
            log("recording exceeds file limit; live transcription only")
        } catch (_: IOException) {
            return fail("Cannot save audio on the phone")
        }
        if (!unavailable) transcriber!!.audio(pcm)
    }

    private fun submit() {
        finishedAudio = try {
            if (exceedsFileLimit) null else recording!!.seal()
        } catch (_: IOException) {
            return fail("Could not finish recording")
        }
        phase = Phase.FINISHING
        if (unavailable) admit(null) else transcriber!!.finish()
    }

    @Synchronized
    override fun onDelta(text: String) {
        if (!unavailable && (phase == Phase.RECORDING || phase == Phase.FINISHING)) {
            reply(JSONObject().put("type", "delta").put("text", text))
        }
    }

    @Synchronized
    override fun onDone(text: String) {
        if (!unavailable && phase == Phase.FINISHING) admit(text.trim())
    }

    @Synchronized
    override fun onError(message: String) {
        if (phase == Phase.CLOSED || unavailable) return
        if (exceedsFileLimit) return fail(TOO_LONG)
        unavailable = true
        // Never log or forward provider errors that might echo private data.
        log("live transcription unavailable; using file transcription on send")
        if (phase != Phase.NEW) notifyUnavailable()
        if (phase == Phase.FINISHING) admit(null)
    }

    private fun notifyUnavailable() {
        reply(JSONObject().put("type", "transcription_unavailable"))
    }

    /** Null = no reliable final answer. Empty = authoritative no speech. */
    private fun admit(text: String?) {
        if (text == null && exceedsFileLimit) return fail(TOO_LONG)
        val audio = if (text == null) finishedAudio else null
        val deferred = audio != null
        val heard = deferred || !text.isNullOrEmpty()
        if (heard) {
            val meta = Meta(
                text.orEmpty(), startedAtMs, CLIENT_NAME, System.currentTimeMillis(),
                dumpSession = if (deferred) dumpSession else null,
                watchAudio = deferred,
            )
            val accepted = try {
                enqueue(meta, audio)
            } catch (_: Exception) {
                return fail("Could not queue the message")
            }
            if (accepted && text != null) {
                finishedAudio?.let { dumps?.watch(dumpSession, startedAtMs, it, text, live = true) }
            }
        }
        val result = JSONObject().put("type", "done").put("heard", heard)
        if (deferred) result.put("deferred", true)
        val how = when {
            deferred -> "queued audio"
            heard -> "queued text"
            else -> "done, no speech"
        }
        finish(how, CloseCode.NormalClosure, result)
    }

    private fun fail(why: String) {
        finish("failed — $why", CloseCode.PolicyViolation, JSONObject().put("type", "error").put("message", why))
    }

    private fun discardScratch() {
        phase = Phase.CLOSED
        transcriber?.cancel()
        try {
            recording?.close()
        } catch (_: IOException) {
            log("could not close recording")
        }
    }

    private fun finish(how: String, code: CloseCode, result: JSONObject? = null) {
        outcome = how
        discardScratch()
        if (result != null) reply(result)
        try {
            close(code, how.take(MAX_CLOSE_REASON), false)
        } catch (_: IOException) {
            // Already closed.
        }
    }

    private fun reply(json: JSONObject) {
        try {
            send(json.toString())
        } catch (_: IOException) {
            // The client has gone; onClose handles cleanup.
        }
    }

    @Synchronized
    override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
        // Before end, a lost client is not permission to send. After end,
        // preserve its confirmed recording even if the reply cannot reach it.
        if (phase == Phase.FINISHING) admit(null)
        else if (phase != Phase.CLOSED) discardScratch()
        val tenths = (recording?.bytes ?: 0) / (WatchRecording.BYTES_PER_SECOND / 10)
        log("stream closed — $outcome, ${tenths / 10}.${tenths % 10} s of audio")
    }

    override fun onPong(pong: WebSocketFrame) = Unit

    override fun onException(exception: IOException) = Unit // onClose follows

    companion object {
        private const val VERSION = 2
        private const val TOO_LONG = "Offline recording exceeds 12 min 30 s"
        const val CLIENT_NAME = "pebble-watch"
        private const val MAX_CLOSE_REASON = 60
    }
}

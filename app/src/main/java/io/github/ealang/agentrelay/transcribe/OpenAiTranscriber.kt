package io.github.ealang.agentrelay.transcribe

import java.util.Base64
import java.util.Timer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.schedule
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * Transcription by OpenAI's realtime API: one WebSocket per recording, audio
 * appended as it arrives, text coming back in pieces while the speaker is
 * still talking.
 *
 * The session has no turn detection, so the whole recording is one turn,
 * closed by the commit that [finish] sends. The final text is the service's
 * `completed` transcript for that turn; the pieces before it are only for
 * showing progress.
 *
 * OkHttp queues messages sent before the socket is open, so the session
 * setup and the first audio go out without waiting for the handshake.
 */
class OpenAiTranscriber(
    client: OkHttpClient,
    key: String,
    private val listener: Transcriber.Listener,
    url: String = URL,
    private val finishTimeoutMs: Long = FINISH_TIMEOUT_MS,
    private val model: String = DEFAULT_MODEL,
) : Transcriber {

    private val lock = Any()
    private val resampler = Resampler()

    // A completion can arrive before the commit receipt. Only the receipt
    // identifies the turn to submit; preview deltas never decide this.
    private var committedId: String? = null
    private val completed = mutableMapOf<String, String>()
    private var sentAudio = false
    private var finishing = false
    private var over = false
    private var timeout: Timer? = null

    private val socket: WebSocket

    init {
        // A fast handshake failure may call end() on another thread before
        // newWebSocket returns. Publish the socket before releasing the lock.
        synchronized(lock) {
            socket = client.newBuilder().pingInterval(5, TimeUnit.SECONDS).build().newWebSocket(
                Request.Builder().url(url).header("Authorization", "Bearer $key").build(),
                Events(),
            )
        }
        send(
            JSONObject()
                .put("type", "session.update")
                .put(
                    "session",
                    JSONObject()
                        .put("type", "transcription")
                        .put(
                            "audio",
                            JSONObject().put(
                                "input",
                                JSONObject()
                                    .put("format", JSONObject().put("type", "audio/pcm").put("rate", RATE))
                                    .put("transcription", JSONObject().put("model", model))
                                    .put("turn_detection", JSONObject.NULL),
                            ),
                        ),
                )
                .toString(),
        )
    }

    private fun send(message: String) {
        if (!socket.send(message)) end { listener.onError("Cannot reach OpenAI") }
    }

    override fun audio(pcm: ByteArray) {
        val converted = synchronized(lock) {
            if (over || finishing) return
            resampler.feed(pcm).also { if (it.isNotEmpty()) sentAudio = true }
        }
        if (converted.isEmpty()) return
        send(
            JSONObject()
                .put("type", "input_audio_buffer.append")
                .put("audio", Base64.getEncoder().encodeToString(converted))
                .toString(),
        )
    }

    override fun finish() {
        val empty = synchronized(lock) {
            if (over || finishing) return
            if (sentAudio) {
                finishing = true
                timeout = Timer("transcribe-finish", true).apply {
                    schedule(finishTimeoutMs) {
                        end { listener.onError("OpenAI did not answer") }
                    }
                }
            }
            !sentAudio
        }
        // Committing an empty buffer is an error on the service's side;
        // nothing recorded is simply no text.
        if (empty) return end { listener.onDone("") }
        send(JSONObject().put("type", "input_audio_buffer.commit").toString())
    }

    override fun cancel() = end {}

    /** The one way out: nothing is reported after [report] has run. */
    private fun end(report: () -> Unit) {
        synchronized(lock) {
            if (over) return
            over = true
            timeout?.cancel()
        }
        socket.close(1000, null)
        report()
    }

    private inner class Events : WebSocketListener() {

        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = try {
                JSONObject(text)
            } catch (e: Exception) {
                return
            }
            when (val type = event.optString("type")) {
                "conversation.item.input_audio_transcription.delta" -> {
                    val delta = event.optString("delta")
                    if (delta.isEmpty() || synchronized(lock) { over }) return
                    listener.onDelta(delta)
                }
                "input_audio_buffer.committed",
                "conversation.item.input_audio_transcription.completed",
                -> {
                    val id = (event.opt("item_id") as? String)?.takeIf { it.isNotBlank() } ?: return
                    val final = synchronized(lock) {
                        if (over || !finishing) return
                        if (type == "input_audio_buffer.committed") {
                            if (committedId == null) committedId = id
                        } else {
                            completed[id] = (event.opt("transcript") as? String)?.trim() ?: return
                        }
                        // Missing or mismatched replies leave the normal finish
                        // timeout in charge, so the phone can use saved audio.
                        completed[committedId ?: return] ?: return
                    }
                    end { listener.onDone(final) }
                }
                "conversation.item.input_audio_transcription.failed", "error" ->
                    end { listener.onError("OpenAI: " + reason(event)) }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val why = when (response?.code) {
                null -> "Cannot reach OpenAI"
                401 -> "OpenAI refused the API key"
                else -> "OpenAI: HTTP ${response.code}"
            }
            end { listener.onError(why) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            end { listener.onError("OpenAI closed the connection") }
        }

        private fun reason(event: JSONObject): String =
            event.optJSONObject("error")?.optString("message")?.ifBlank { null }
                ?: "transcription failed"
    }

    companion object {
        const val URL = "wss://api.openai.com/v1/realtime?intent=transcription"
        const val DEFAULT_MODEL = "gpt-live-transcribe"

        /** The one input rate the service documents for PCM. */
        private const val RATE = 24000

        /** How long the final transcript may take after the recording ends. */
        private const val FINISH_TIMEOUT_MS = 10_000L
    }
}

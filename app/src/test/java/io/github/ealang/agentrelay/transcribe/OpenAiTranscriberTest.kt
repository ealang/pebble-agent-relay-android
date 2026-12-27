package io.github.ealang.agentrelay.transcribe

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The realtime client against a local WebSocket server playing the service. */
class OpenAiTranscriberTest {

    private val server = MockWebServer()
    private val client = OkHttpClient()

    /** What the client sent, and the socket to answer on. */
    private val received = LinkedBlockingQueue<JSONObject>()
    private val sockets = LinkedBlockingQueue<WebSocket>()
    private val started = java.util.concurrent.CopyOnWriteArrayList<Transcriber>()
    private val opened = java.util.concurrent.CopyOnWriteArrayList<WebSocket>()

    /** What the transcriber reported. */
    private val reports = LinkedBlockingQueue<Pair<String, String>>()
    private val listener = object : Transcriber.Listener {
        override fun onDelta(text: String) { reports += "delta" to text }
        override fun onDone(text: String) { reports += "done" to text }
        override fun onError(message: String) { reports += "error" to message }
    }

    @After
    fun stop() {
        started.forEach { it.cancel() }
        opened.forEach { it.close(1000, null) }
        client.dispatcher.executorService.shutdownNow()
        server.shutdown()
    }

    private fun serveWebSocket() {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened += webSocket
                sockets += webSocket
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
            override fun onMessage(webSocket: WebSocket, text: String) { received += JSONObject(text) }
        }))
    }

    private fun start(finishTimeoutMs: Long = 5_000, model: String = OpenAiTranscriber.DEFAULT_MODEL) = OpenAiTranscriber(
        client, "test-key", listener,
        url = server.url("/v1/realtime?intent=transcription").toString(),
        finishTimeoutMs = finishTimeoutMs,
        model = model,
    ).also { started += it }

    private fun <T> LinkedBlockingQueue<T>.next(): T =
        poll(5, TimeUnit.SECONDS) ?: error("nothing arrived")

    private fun delta(item: String, text: String) = JSONObject()
        .put("type", "conversation.item.input_audio_transcription.delta")
        .put("item_id", item).put("delta", text).toString()

    private fun committed(item: String) = JSONObject()
        .put("type", "input_audio_buffer.committed").put("item_id", item).toString()

    private fun completed(item: String, text: String) = JSONObject()
        .put("type", "conversation.item.input_audio_transcription.completed")
        .put("item_id", item).put("transcript", text).toString()

    @Test
    fun `a recording is set up, streamed, committed and answered`() {
        serveWebSocket()
        val transcriber = start()
        val socket = sockets.next()

        val request = server.takeRequest()
        assertEquals("Bearer test-key", request.getHeader("Authorization"))
        assertEquals("/v1/realtime?intent=transcription", request.path)

        val session = received.next()
        assertEquals("session.update", session.getString("type"))
        val input = session.getJSONObject("session").getJSONObject("audio").getJSONObject("input")
        assertEquals("transcription", session.getJSONObject("session").getString("type"))
        assertEquals("gpt-live-transcribe", input.getJSONObject("transcription").getString("model"))
        assertEquals(24000, input.getJSONObject("format").getInt("rate"))
        assertEquals("audio/pcm", input.getJSONObject("format").getString("type"))
        assertEquals(true, input.isNull("turn_detection") && input.has("turn_detection"))

        // A tenth of a second at 16 kHz goes out as (nearly) a tenth at 24 kHz.
        transcriber.audio(ByteArray(3200))
        val append = received.next()
        assertEquals("input_audio_buffer.append", append.getString("type"))
        assertEquals(4800 - 6, java.util.Base64.getDecoder().decode(append.getString("audio")).size)

        socket.send(delta("a", "Hello"))
        assertEquals("delta" to "Hello", reports.next())
        socket.send(delta("a", " wor"))
        assertEquals("delta" to " wor", reports.next())

        transcriber.finish()
        assertEquals("input_audio_buffer.commit", received.next().getString("type"))
        socket.send(committed("a"))
        // The completed transcript replaces the pieces.
        socket.send(completed("a", "Hello, world."))
        assertEquals("done" to "Hello, world.", reports.next())
    }

    private fun finishRecording(timeoutMs: Long = 5_000): WebSocket {
        serveWebSocket()
        val transcriber = start(finishTimeoutMs = timeoutMs)
        val socket = sockets.next()
        received.next() // session.update
        transcriber.audio(ByteArray(3200))
        received.next() // audio append
        transcriber.finish()
        assertEquals("input_audio_buffer.commit", received.next().getString("type"))
        return socket
    }

    @Test
    fun `only the committed item can finish the recording`() {
        val socket = finishRecording()
        socket.send(committed("wanted"))
        socket.send(completed("other", "Unrelated"))
        socket.send(completed("wanted", " Correct. "))
        assertEquals("done" to "Correct.", reports.next())
    }

    @Test
    fun `early completions wait for the receipt even for silence`() {
        val socket = finishRecording()
        socket.send(completed("wanted", ""))
        socket.send(completed("other", "Unrelated"))
        assertNull(reports.poll(200, TimeUnit.MILLISECONDS))
        socket.send(committed("wanted"))
        assertEquals("done" to "", reports.next())
    }

    @Test
    fun `missing or mismatched IDs time out instead of submitting text`() {
        val socket = finishRecording(timeoutMs = 500)
        socket.send(committed(""))
        socket.send(completed("", "Unknown"))
        socket.send(committed("wanted"))
        socket.send(completed("other", "Unrelated"))
        assertEquals("error" to "OpenAI did not answer", reports.next())
    }

    @Test
    fun `finishing with no audio is empty text and no commit`() {
        serveWebSocket()
        val transcriber = start()
        received.next() // session.update
        transcriber.finish()
        assertEquals("done" to "", reports.next())
        assertNull(received.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a service error is reported with its message`() {
        serveWebSocket()
        start()
        sockets.next().send(
            JSONObject().put("type", "error")
                .put("error", JSONObject().put("message", "quota exceeded")).toString(),
        )
        assertEquals("error" to "OpenAI: quota exceeded", reports.next())
    }

    @Test
    fun `a rejected key says so`() {
        server.enqueue(MockResponse().setResponseCode(401))
        start()
        assertEquals("error" to "OpenAI refused the API key", reports.next())
    }

    @Test
    fun `timeout reports a failure instead of submitting preview text`() {
        serveWebSocket()
        val transcriber = start(finishTimeoutMs = 200)
        val socket = sockets.next()
        transcriber.audio(ByteArray(3200))
        socket.send(delta("a", "Hello"))
        assertEquals("delta" to "Hello", reports.next())
        socket.send(delta("a", " "))
        socket.send(delta("a", "world"))
        assertEquals("delta" to " ", reports.next())
        assertEquals("delta" to "world", reports.next())
        transcriber.finish()
        assertEquals("error" to "OpenAI did not answer", reports.next())
        socket.send(completed("a", "late"))
        assertNull(reports.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `nothing is reported after cancel`() {
        serveWebSocket()
        val transcriber = start()
        val socket = sockets.next()
        transcriber.cancel()
        socket.send(delta("a", "Hello"))
        assertNull(reports.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `selected live model goes in the session update`() {
        serveWebSocket()
        start(model = "custom-live")
        val input = received.next().getJSONObject("session").getJSONObject("audio").getJSONObject("input")
        assertEquals("custom-live", input.getJSONObject("transcription").getString("model"))
    }
}

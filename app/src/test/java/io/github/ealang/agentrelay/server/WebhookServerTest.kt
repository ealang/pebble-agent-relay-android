package io.github.ealang.agentrelay.server

import io.github.ealang.agentrelay.pipeline.Meta
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL

/**
 * Boots the real server on an ephemeral loopback port and speaks HTTP to it —
 * NanoHTTPD is plain JVM code, so the whole request path runs in a unit test.
 */
class WebhookServerTest {

    private val token = "test-token"
    private val enqueued = mutableListOf<Meta>()
    private var enqueueError: Exception? = null
    private val logged = mutableListOf<String>()

    private var port = 0
    private lateinit var server: WebhookServer

    @Before
    fun start() {
        port = ServerSocket(0).use { it.localPort }
        server = WebhookServer(
            port = port,
            token = token,
            onDied = {},
            log = { logged += it },
            enqueue = { meta ->
                enqueueError?.let { throw it }
                enqueued += meta
            },
        )
        server.start()
    }

    @After
    fun stop() {
        server.stop()
    }

    private fun request(
        path: String,
        method: String = "POST",
        auth: String? = "Bearer $token",
        form: Map<String, String>? = null,
    ): Pair<Int, JSONObject> {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.requestMethod = method
        auth?.let { conn.setRequestProperty("Authorization", it) }
        if (form != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = form.entries.joinToString("&") { (k, v) ->
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }
            conn.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = conn.responseCode
        val stream = if (code < 400) conn.inputStream else conn.errorStream
        val text = stream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return code to JSONObject(text)
    }

    @Test
    fun `unknown path is 404 even without a token`() {
        val (code, _) = request("/nope", auth = null)
        assertEquals(404, code)
    }

    @Test
    fun `the old health endpoint is gone`() {
        val (code, _) = request("/health", method = "GET", auth = null)
        assertEquals(404, code)
    }

    @Test
    fun `missing token is rejected`() {
        val (code, _) = request("/index", auth = null, form = mapOf("transcription" to "hi"))
        assertEquals(401, code)
        assertEquals(0, enqueued.size)
    }

    @Test
    fun `wrong token is rejected`() {
        val (code, _) = request("/index", auth = "Bearer wrong", form = mapOf("transcription" to "hi"))
        assertEquals(401, code)
        assertEquals(0, enqueued.size)
    }

    @Test
    fun `GET on the webhook is method not allowed`() {
        val (code, _) = request("/index", method = "GET")
        assertEquals(405, code)
    }

    @Test
    fun `no transcription field is a 400`() {
        val (code, body) = request("/index", form = mapOf("other" to "x"))
        assertEquals(400, code)
        assertTrue(body.getString("error").contains("transcription"))
        assertEquals(0, enqueued.size)
    }

    @Test
    fun `blank transcription is a 400`() {
        val (code, _) = request("/index", form = mapOf("transcription" to "   "))
        assertEquals(400, code)
        assertEquals(0, enqueued.size)
    }

    @Test
    fun `a good message is queued with its fields parsed`() {
        val (code, body) = request(
            "/index",
            form = mapOf(
                "transcription" to "  hello world ",
                "recordedAt" to "2026-08-31T22:14:03Z",
                "client" to "pebble",
            ),
        )
        assertEquals(200, code)
        assertEquals("queued", body.getString("status"))
        assertEquals(1, enqueued.size)
        val meta = enqueued[0]
        assertEquals("hello world", meta.text)
        assertEquals(1_788_214_443_000L, meta.recordedAtMs)
        assertEquals("pebble", meta.client)
        assertTrue(meta.receivedAtMs > 0)
    }

    @Test
    fun `recordedAt also accepts epoch milliseconds`() {
        val (code, _) = request(
            "/index",
            form = mapOf("transcription" to "hi", "recordedAt" to "1756678443000"),
        )
        assertEquals(200, code)
        assertEquals(1_756_678_443_000L, enqueued[0].recordedAtMs)
    }

    @Test
    fun `unparseable recordedAt falls back to zero rather than failing`() {
        val (code, _) = request(
            "/index",
            form = mapOf("transcription" to "hi", "recordedAt" to "yesterday-ish"),
        )
        assertEquals(200, code)
        assertEquals(0L, enqueued[0].recordedAtMs)
    }

    @Test
    fun `enqueue failure surfaces as a 500 so the sender retries`() {
        enqueueError = RuntimeException("disk full")
        val (code, body) = request("/index", form = mapOf("transcription" to "hi"))
        assertEquals(500, code)
        assertTrue(body.getString("error").contains("queue"))
    }

    @Test
    fun `every request lands one line in the debug log`() {
        request("/nope", method = "GET", auth = null)
        request("/index", form = mapOf("transcription" to "hi"))
        assertEquals(2, logged.size)
        assertTrue(logged[0].startsWith("GET /nope"))
        assertTrue(logged[1].startsWith("POST /index"))
    }

    // --- The audio stream ---------------------------------------------------

    /** A WebSocket client that collects the server's messages. */
    private class StreamClient(port: Int) : java.net.http.WebSocket.Listener {
        val messages = java.util.concurrent.LinkedBlockingQueue<JSONObject>()
        val closed = java.util.concurrent.CountDownLatch(1)
        private val partial = StringBuilder()
        val socket: java.net.http.WebSocket = java.net.http.HttpClient.newHttpClient()
            .newWebSocketBuilder()
            .buildAsync(java.net.URI("ws://127.0.0.1:$port/stream"), this)
            .get(5, java.util.concurrent.TimeUnit.SECONDS)

        override fun onText(
            webSocket: java.net.http.WebSocket,
            data: CharSequence,
            last: Boolean,
        ): java.util.concurrent.CompletionStage<*>? {
            partial.append(data)
            if (last) {
                messages += JSONObject(partial.toString())
                partial.setLength(0)
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(
            webSocket: java.net.http.WebSocket,
            statusCode: Int,
            reason: String,
        ): java.util.concurrent.CompletionStage<*>? {
            closed.countDown()
            return null
        }

        override fun onError(webSocket: java.net.http.WebSocket, error: Throwable) {
            closed.countDown()
        }

        fun send(json: JSONObject) {
            socket.sendText(json.toString(), true).get(5, java.util.concurrent.TimeUnit.SECONDS)
        }

        fun next(): JSONObject =
            messages.poll(5, java.util.concurrent.TimeUnit.SECONDS) ?: error("no message from the server")
    }

    private fun audio(seconds: Double): JSONObject {
        val pcm = ByteArray((seconds * 32000).toInt())
        return JSONObject().put("type", "audio")
            .put("data", java.util.Base64.getEncoder().encodeToString(pcm))
    }

    @Test
    fun `a stream reports the audio it received and ends with done`() {
        val client = StreamClient(port)
        client.send(JSONObject().put("type", "hello").put("token", token))
        assertEquals("ready", client.next().getString("type"))

        repeat(5) { client.send(audio(0.1)) }
        val text = client.next()
        assertEquals("text", text.getString("type"))
        assertEquals("Phone heard 0.5 s in 5 chunks", text.getString("text"))

        client.send(JSONObject().put("type", "ping"))
        client.send(audio(0.1))
        client.send(JSONObject().put("type", "end"))
        val done = client.next()
        assertEquals("done", done.getString("type"))
        assertEquals("Phone heard 0.6 s in 6 chunks", done.getString("text"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `a stream with the wrong token is refused and closed`() {
        val client = StreamClient(port)
        client.send(JSONObject().put("type", "hello").put("token", "wrong"))
        val error = client.next()
        assertEquals("error", error.getString("type"))
        assertEquals("wrong token", error.getString("message"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `audio before hello is refused`() {
        val client = StreamClient(port)
        client.send(audio(0.1))
        assertEquals("error", client.next().getString("type"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `a plain request to the stream path says the app is reachable`() {
        val (code, body) = request("/stream", method = "GET")
        assertEquals(200, code)
        assertEquals("reachable", body.getString("status"))
        assertEquals(401, request("/stream", method = "GET", auth = null).first)
    }

    @Test
    fun `a WebSocket to any other path is not upgraded`() {
        val failed = runCatching {
            java.net.http.HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(java.net.URI("ws://127.0.0.1:$port/index"), object : java.net.http.WebSocket.Listener {})
                .get(5, java.util.concurrent.TimeUnit.SECONDS)
        }.isFailure
        assertTrue(failed)
    }
}

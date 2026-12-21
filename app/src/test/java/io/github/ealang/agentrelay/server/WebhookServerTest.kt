package io.github.ealang.agentrelay.server

import io.github.ealang.agentrelay.dump.RecordingDumps
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executor
import io.github.ealang.agentrelay.pipeline.MessageStore
import io.github.ealang.agentrelay.pipeline.Meta
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import io.github.ealang.agentrelay.transcribe.Transcriber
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

    @get:Rule val temp = TemporaryFolder()
    private val scratch by lazy { File(temp.root, "scratch") }
    private val store by lazy { MessageStore(temp.root) }
    @Volatile private var captureId: String? = null
    private val samples = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, ByteArray>>()
    private val token = "test-token"
    private val enqueued = mutableListOf<Meta>()
    private var enqueueError: Exception? = null
    private val logged = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** Stands in for the transcription service: reports what it was fed. */
    private class FakeTranscriber(val listener: Transcriber.Listener) : Transcriber {
        var bytes = 0
        @Volatile var cancelled = false
        override fun audio(pcm: ByteArray) {
            bytes += pcm.size
            if (bytes == 3200) listener.onDelta("heard")
            if (bytes == 16000) listener.onDelta(" $bytes bytes")
        }
        var finalText: String? = null
        @Volatile var holdFinal = false
        val finishing = java.util.concurrent.CountDownLatch(1)
        override fun finish() {
            finishing.countDown()
            if (!holdFinal) listener.onDone(finalText ?: "final $bytes bytes")
        }
        override fun cancel() {
            cancelled = true
        }
    }

    private val transcribers = java.util.concurrent.CopyOnWriteArrayList<FakeTranscriber>()
    private var haveTranscriber = true
    @Volatile private var startOffline = false
    @Volatile private var factory: ((Transcriber.Listener) -> Transcriber)? = null

    private var port = 0
    private lateinit var server: WebhookServer

    @Before
    fun start() {
        port = ServerSocket(0).use { it.localPort }
        server = WebhookServer(
            port = port,
            token = token,
            watchScratch = scratch,
            dumps = RecordingDumps(File(temp.root, "cache"), { captureId }, Executor { it.run() }, { sample ->
                samples += Triple(sample.name, sample.text, ByteArrayOutputStream().also(sample::writeAudio).toByteArray())
            }, {}),
            onDied = {},
            log = { logged += it },
            enqueue = { meta, recording ->
                enqueueError?.let { throw it }
                val admitted = store.enqueueOnce(meta, recording)
                enqueued += meta
                admitted != null
            },
            transcribe = { listener ->
                factory?.invoke(listener) ?: if (haveTranscriber) FakeTranscriber(listener).also {
                    transcribers += it
                    if (startOffline) listener.onError("offline")
                } else null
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


    private fun postIndex(audio: ByteArray? = null, text: String? = null, size: Int? = audio?.size): Int {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            if (audio != null) addFormDataPart("audio", "input.m4a", audio.toRequestBody("audio/mp4".toMediaType()))
            if (text != null) addFormDataPart("transcription", text)
            if (audio == null) addFormDataPart("test", "true")
            addFormDataPart("recordedAt", "1700000000000")
            addFormDataPart("client", "ring")
        }.build()
        val req = Request.Builder().url("http://127.0.0.1:$port/index")
            .header("Authorization", "Bearer $token")
            .header("X-Index-Delivery", "delivery-test")
            .apply { if (size != null) header("X-Audio-Size", size.toString()) }
            .post(body).build()
        return OkHttpClient().newCall(req).execute().use { it.code }
    }

    @Test
    fun `Index multipart recording survives the request and a restart`() {
        val bytes = ByteArray(100_000) { it.toByte() }
        assertEquals(200, postIndex(bytes))
        assertEquals(200, postIndex(bytes))
        val item = MessageStore(temp.root).pending().single()
        assertTrue(item.meta.recordingOnly)
        assertEquals("delivery-test", item.meta.deliveryId)
        assertEquals(1700000000000L, item.meta.recordedAtMs)
        assertTrue(item.recording.readBytes().contentEquals(bytes))
    }

    @Test
    fun `Both uses the supplied text and keeps no audio`() {
        assertEquals(200, postIndex(byteArrayOf(1, 2), "Pebble text"))
        val item = store.pending().single()
        assertEquals("Pebble text", item.meta.text)
        assertEquals(false, item.meta.recordingOnly)
        assertEquals(false, item.recording.exists())
    }

    @Test
    fun `test event still queues a normal text message`() {
        assertEquals(200, postIndex(text = "Index webhook test event"))
        assertEquals("Index webhook test event", store.pending().single().meta.text)
    }

    @Test
    fun `empty and truncated recordings or an audio field with only a path are rejected`() {
        assertEquals(400, postIndex(byteArrayOf()))
        assertEquals(400, postIndex(byteArrayOf(1), size = 2))
        val path = temp.newFile().apply { writeText("not a recording") }.path
        assertEquals(400, request("/index", form = mapOf("audio" to path)).first)
        assertTrue(store.pending().isEmpty())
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

        fun hello(token: String) {
            send(JSONObject().put("type", "hello").put("version", 2).put("token", token))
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
    fun `a stream relays the transcriber's text and ends with done`() {
        val client = StreamClient(port)
        client.hello(token)
        val ready = client.next()
        assertEquals("ready", ready.getString("type"))
        assertEquals(2, ready.getInt("version"))

        repeat(5) { client.send(audio(0.1)) }
        client.send(JSONObject().put("type", "ping"))
        for (piece in listOf("heard", " 16000 bytes")) {
            val delta = client.next()
            assertEquals("delta", delta.getString("type"))
            assertEquals(piece, delta.getString("text"))
        }

        client.send(JSONObject().put("type", "end"))
        val done = client.next()
        assertEquals("done", done.getString("type"))
        assertTrue(done.getBoolean("heard"))
        assertTrue(!done.has("text"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val meta = enqueued.single()
        assertEquals("final 16000 bytes", meta.text)
        assertEquals("pebble-watch", meta.client)
        assertTrue(meta.recordedAtMs > 0)
        assertTrue(!store.pending().single().recording.exists())
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test
    fun `a recording with no speech ends in done and queues nothing`() {
        val client = StreamClient(port)
        client.hello(token)
        assertEquals("ready", client.next().getString("type"))
        transcribers.single().finalText = "  "
        client.send(audio(0.2))
        client.send(JSONObject().put("type", "end"))
        val done = client.next()
        assertEquals("done", done.getString("type"))
        assertTrue(!done.getBoolean("heard"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, enqueued.size)
    }

    @Test
    fun `a transcript that cannot be queued is an error, not done`() {
        enqueueError = RuntimeException("disk full")
        val client = StreamClient(port)
        client.hello(token)
        assertEquals("ready", client.next().getString("type"))
        client.send(JSONObject().put("type", "end"))
        val error = client.next()
        assertEquals("error", error.getString("type"))
        assertEquals("Could not queue the message", error.getString("message"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `midstream loss preserves both sides of the outage and ignores late results`() {
        val client = StreamClient(port)
        client.hello(token)
        assertEquals("ready", client.next().getString("type"))
        val before = ByteArray(3200) { it.toByte() }
        val after = ByteArray(3200) { (3 * it).toByte() }
        fun send(bytes: ByteArray) = client.send(JSONObject().put("type", "audio")
            .put("data", java.util.Base64.getEncoder().encodeToString(bytes)))
        send(before)
        assertEquals("heard", client.next().getString("text"))
        val live = transcribers.single()
        live.listener.onError("private provider error")
        assertEquals("transcription_unavailable", client.next().getString("type"))
        live.listener.onDelta("late preview")
        live.listener.onDone("partial")
        live.listener.onError("duplicate")
        send(after)
        assertTrue(store.pending().isEmpty())
        client.send(JSONObject().put("type", "end"))
        val done = client.next()
        assertEquals("done", done.getString("type"))
        assertTrue(done.getBoolean("heard") && done.getBoolean("deferred"))
        live.listener.onDone("late")
        assertEquals(3200, live.bytes)
        assertEquals(1, enqueued.size)
        val item = MessageStore(temp.root).pending().single()
        assertTrue(item.meta.recordingOnly && item.meta.watchAudio)
        assertEquals("", item.meta.text)
        assertEquals("recording.wav", item.recording.name)
        val wav = item.recording.readBytes()
        assertEquals("RIFF", String(wav, 0, 4))
        assertTrue((before + after).contentEquals(wav.copyOfRange(44, wav.size)))
        assertTrue(scratch.list()!!.isEmpty())
        assertTrue(logged.none { "private provider error" in it })
    }

    private fun offline(): StreamClient {
        startOffline = true
        val client = StreamClient(port)
        client.hello(token)
        assertEquals("ready", client.next().getString("type"))
        assertEquals("transcription_unavailable", client.next().getString("type"))
        return client
    }

    @Test
    fun `offline queues the entire long recording and waits for a transcript to export`() {
        captureId = "enabled"
        val client = offline()
        val chunk = audio(10.0)
        repeat(80) { client.send(chunk) }
        client.send(JSONObject().put("type", "end"))
        assertTrue(client.next().getBoolean("deferred"))
        val item = MessageStore(temp.root).pending().single()
        assertEquals(25_600_044L, item.recording.length())
        assertEquals("enabled", item.meta.dumpSession)
        assertTrue(samples.isEmpty())
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test
    fun `long recordings can finish live or queue the entire audio on fallback`() {
        val chunk = audio(10.0)
        for (failLive in listOf(false, true)) {
            val client = StreamClient(port)
            client.hello(token)
            client.next()
            val live = transcribers.last()
            live.holdFinal = failLive
            repeat(80) { client.send(chunk) }
            client.send(JSONObject().put("type", "end"))
            if (failLive) {
                assertTrue(live.finishing.await(5, java.util.concurrent.TimeUnit.SECONDS))
                live.listener.onError("connection lost")
                assertEquals("transcription_unavailable", client.next().getString("type"))
                assertTrue(client.next().getBoolean("deferred"))
            } else {
                assertEquals("done", client.next().getString("type"))
            }
            assertTrue(scratch.list()!!.isEmpty())
        }
        val items = store.pending()
        assertEquals(2, items.size)
        assertEquals("final 25600000 bytes", items.single { !it.meta.watchAudio }.meta.text)
        assertEquals(25_600_044L, items.single { it.meta.watchAudio }.recording.length())
    }

    @Test
    fun `offline with no microphone data queues nothing`() {
        val client = offline()
        client.send(JSONObject().put("type", "end"))
        val done = client.next()
        assertEquals("done", done.getString("type"))
        assertTrue(!done.getBoolean("heard") && !done.optBoolean("deferred"))
        assertTrue(store.pending().isEmpty())
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test
    fun `no false success on storage failure when submitting offline`() {
        enqueueError = java.io.IOException("full")
        val client = offline()
        client.send(audio(0.1))
        client.send(JSONObject().put("type", "end"))
        assertEquals("error", client.next().getString("type"))
        assertTrue(store.pending().isEmpty())
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test
    fun `never submit a truncated sample`() {
        val client = offline()
        client.send(JSONObject().put("type", "audio").put("data", "AA=="))
        client.send(JSONObject().put("type", "end"))
        assertEquals("error", client.next().getString("type"))
        assertTrue(store.pending().isEmpty())
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test
    fun `cancel after preview loss deletes audio without queueing`() {
        val client = offline()
        client.send(audio(0.1))
        client.send(JSONObject().put("type", "cancel"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(store.pending().isEmpty())
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test
    fun `a client disappearing before end never submits a recording`() {
        val client = StreamClient(port)
        client.hello(token)
        client.next()
        client.send(audio(0.1))
        client.next()
        client.socket.abort()
        val until = System.nanoTime() + 3_000_000_000L
        while (scratch.list()!!.isNotEmpty() && System.nanoTime() < until) Thread.sleep(10)
        assertTrue(scratch.list()!!.isEmpty())
        assertTrue(store.pending().isEmpty())
        assertTrue(transcribers.single().cancelled)
    }

    @Test
    fun `a lost client after end preserves the confirmed recording once`() {
        val client = StreamClient(port)
        client.hello(token)
        client.next()
        val live = transcribers.single()
        live.holdFinal = true
        client.send(audio(0.1))
        client.next()
        client.send(JSONObject().put("type", "end"))
        assertTrue(live.finishing.await(3, java.util.concurrent.TimeUnit.SECONDS))
        client.socket.abort()
        val until = System.nanoTime() + 3_000_000_000L
        while (scratch.list()!!.isNotEmpty() && System.nanoTime() < until) Thread.sleep(10)
        live.listener.onDone("late")
        assertTrue(scratch.list()!!.isEmpty())
        assertTrue(store.pending().single().meta.watchAudio)
        assertEquals(1, enqueued.size)
    }

    @Test
    fun `cancel while waiting on the final transcript prevents late admission`() {
        val client = StreamClient(port)
        client.hello(token)
        client.next()
        val live = transcribers.single()
        live.holdFinal = true
        client.send(audio(0.1))
        client.next()
        client.send(JSONObject().put("type", "end"))
        assertTrue(live.finishing.await(3, java.util.concurrent.TimeUnit.SECONDS))
        client.send(JSONObject().put("type", "cancel"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        live.listener.onDone("late")
        live.listener.onError("late")
        assertTrue(scratch.list()!!.isEmpty())
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `timeout after Select queues the full WAV and not the preview`() {
        val cloud = okhttp3.mockwebserver.MockWebServer()
        val http = OkHttpClient()
        cloud.enqueue(okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
            override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                if (JSONObject(text).getString("type") == "input_audio_buffer.append") {
                    webSocket.send("""{"type":"conversation.item.input_audio_transcription.delta","item_id":"a","delta":"partial"}""")
                }
            }
            override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }))
        try {
            val url = cloud.url("/live").toString()
            factory = { listener ->
                io.github.ealang.agentrelay.transcribe.OpenAiTranscriber(http, "demo", listener, url, 250)
            }
            val client = StreamClient(port)
            client.hello(token)
            client.next()
            client.send(audio(0.1))
            assertEquals("partial", client.next().getString("text"))
            repeat(2) { client.send(JSONObject().put("type", "end")) }
            assertEquals("transcription_unavailable", client.next().getString("type"))
            assertTrue(client.next().getBoolean("deferred"))
            assertEquals("", enqueued.single().text)
            assertEquals(3244L, store.pending().single().recording.length())
            assertTrue(scratch.list()!!.isEmpty())
        } finally {
            http.dispatcher.executorService.shutdownNow()
            cloud.shutdown()
        }
    }

    @Test
    fun `cancel discards the recording`() {
        val client = StreamClient(port)
        client.hello(token)
        assertEquals("ready", client.next().getString("type"))
        client.send(JSONObject().put("type", "cancel"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(transcribers.single().cancelled)
        assertEquals(0, enqueued.size)
    }

    @Test
    fun `a stream is refused when no transcription is set up`() {
        haveTranscriber = false
        val client = StreamClient(port)
        client.hello(token)
        val error = client.next()
        assertEquals("error", error.getString("type"))
        assertEquals("No OpenAI key set in the app", error.getString("message"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
    }

    @Test
    fun `an old watchapp cannot start a recording without a working preview`() {
        val client = StreamClient(port)
        client.send(JSONObject().put("type", "hello").put("token", token))
        assertEquals("Update the watchapp", client.next().getString("message"))
        assertTrue(transcribers.isEmpty())
    }

    @Test
    fun `a stream with the wrong token is refused and closed`() {
        val client = StreamClient(port)
        client.hello("wrong")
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
    fun `a plain request to the stream path is not found`() {
        assertEquals(404, request("/stream", method = "GET").first)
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

    @Test
    fun `Both exports exactly one original Index pair without asking for another transcription`() {
        captureId = "yes"
        val upload = ByteArray(13000) { it.toByte() }
        repeat(2) { assertEquals(200, postIndex(upload, "supplied")) }
        val (name, text, audio) = samples.single()
        assertEquals("1700000000000_index_pebble", name)
        assertEquals("supplied", text)
        assertTrue(upload.contentEquals(audio))
        assertEquals(false, store.pending().single().meta.recordingOnly)
    }

    @Test
    fun `recording only waits for worker and keeps the opt-in across a restart`() {
        captureId = "active"
        assertEquals(200, postIndex(byteArrayOf(1, 2, 3)))
        assertEquals("active", MessageStore(temp.root).pending().single().meta.dumpSession)
        assertTrue(samples.isEmpty())
    }

    @Test
    fun `live dump uses the actual final text and the original unresampled microphone bytes`() {
        captureId = "enabled"
        val client = StreamClient(port)
        client.hello(token)
        assertEquals("ready", client.next().getString("type"))
        transcribers.single().finalText = "final words"
        val bytes = ByteArray(3200) { (it * 17).toByte() }
        client.send(JSONObject().put("type", "audio").put("data", java.util.Base64.getEncoder().encodeToString(bytes)))
        assertEquals("heard", client.next().getString("text"))
        client.send(JSONObject().put("type", "end"))
        assertEquals("done", client.next().getString("type"))
        val (name, text, audio) = samples.single()
        assertEquals(enqueued.single().recordedAtMs.toString() + "_pebble_openai-live", name)
        assertEquals("final words", text)
        assertTrue(bytes.contentEquals(audio.copyOfRange(44, audio.size)))
    }

    @Test
    fun `cancelling a live stream with audio removes the temporary capture`() {
        captureId = "enabled"
        val client = StreamClient(port)
        client.hello(token)
        client.next()
        client.send(audio(0.1))
        assertEquals("delta", client.next().getString("type"))
        client.send(JSONObject().put("type", "cancel"))
        assertTrue(client.closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(samples.isEmpty())
        assertTrue(File(temp.root, "cache").list().isNullOrEmpty())
        assertTrue(scratch.list()!!.isEmpty())
    }
}

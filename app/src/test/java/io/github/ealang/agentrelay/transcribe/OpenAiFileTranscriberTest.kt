package io.github.ealang.agentrelay.transcribe

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenAiFileTranscriberTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = MockWebServer()
    private val transcriber = OpenAiFileTranscriber(OkHttpClient(), server.url("/v1/audio/transcriptions").toString())
    private val file by lazy { temp.newFile().apply { writeText("audio bytes") } }

    @After fun stop() = server.shutdown()

    @Test
    fun `sends an authenticated M4A upload with the selected model and reads the text`() {
        server.enqueue(MockResponse().setBody("""{"text":"  hello  "}"""))
        assertEquals(FileTranscription.Text("hello"), transcriber.transcribe(file, "test-key", "custom-model"))
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/audio/transcriptions", request.path)
        assertEquals("Bearer test-key", request.getHeader("Authorization"))
        val form = request.body.readUtf8()
        listOf("name=\"model\"", "custom-model", "name=\"file\"", "recording.m4a", "audio/mp4", "audio bytes")
            .forEach { assertTrue(it, form.contains(it)) }
    }

    @Test
    fun `missing or invalid credentials never send audio`() {
        for (key in listOf("", "invalid\nkey")) {
            assertTrue(transcriber.transcribe(file, key, "model") is FileTranscription.Failed)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `successful responses without text are no speech`() {
        for (body in listOf("{}", """{"text":null}""", """{"text":""}""", """{"text":"   "}""")) {
            server.enqueue(MockResponse().setBody(body))
            assertEquals(FileTranscription.NoSpeech, transcriber.transcribe(file, "test-key", "model"))
        }
    }

    @Test
    fun `temporary failures retry while configuration and malformed responses park`() {
        fun result(code: Int, body: String = "private body"): FileTranscription {
            server.enqueue(MockResponse().setResponseCode(code).setBody(body))
            return transcriber.transcribe(file, "test-key", OpenAiFileTranscriber.DEFAULT_MODEL)
        }
        for (code in listOf(408, 429, 503)) assertTrue(result(code) is FileTranscription.Retry)
        for (code in listOf(400, 401, 403, 413)) {
            val error = result(code) as FileTranscription.Failed
            assertEquals(false, error.reason.contains("private body"))
        }
        assertTrue(result(429, """{"error":{"code":"insufficient_quota"}}""") is FileTranscription.Failed)
        for (body in listOf("invalid", """{"error":{"code":"failed"}}""", """{"text":42}""")) {
            assertTrue(result(200, body) is FileTranscription.Failed)
        }
    }
}

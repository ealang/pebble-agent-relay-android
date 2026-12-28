package io.github.ealang.agentrelay.transcribe

import io.github.ealang.agentrelay.server.WatchRecording
import java.io.RandomAccessFile
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8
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

    @Test
    fun `long watch recording uploads all samples in order as standalone WAVs`() {
        val file = temp.newFile("recording.wav")
        val size = 25_600_002L
        val cut = 12_800_002L
        RandomAccessFile(file, "rw").use {
            it.write(WatchRecording.header(size))
            it.seek(44 + cut - 2)
            it.write(byteArrayOf(1, 2, 3, 4))
            it.seek(44 + size - 1)
            it.write(5)
        }
        for (text in listOf("one", "two")) server.enqueue(MockResponse().setBody("""{"text":"$text"}"""))
        assertEquals(FileTranscription.Text("one two"), transcriber.transcribe(file, "key", "model"))
        for ((index, bytes) in listOf(cut, size - cut).withIndex()) {
            val request = server.takeRequest()
            assertTrue(request.bodySize < 25_000_000)
            val body = request.body
            body.skip(body.indexOf("RIFF".encodeUtf8()))
            assertTrue(WatchRecording.header(bytes).contentEquals(body.readByteArray(44)))
            if (index == 0) {
                body.skip(bytes - 2)
                assertEquals(0x0102, body.readShort().toInt())
            } else {
                assertEquals(0x0304, body.readShort().toInt())
                body.skip(bytes - 3)
                assertEquals(5, body.readByte().toInt())
            }
            assertEquals(0x0d0a, body.readShort().toInt())
        }
        assertEquals(size + 44, file.length())
    }

    @Test
    fun `a failed second part never yields a partial transcript`() {
        val file = temp.newFile("recording.wav")
        RandomAccessFile(file, "rw").use {
            it.write(WatchRecording.header(24_000_002))
            it.setLength(24_000_046)
        }
        server.bodyLimit = 1024
        server.enqueue(MockResponse().setBody("""{"text":"first part"}"""))
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(transcriber.transcribe(file, "key", "model") is FileTranscription.Retry)
        assertEquals(2, server.requestCount)
        assertEquals(24_000_046L, file.length())
    }
}

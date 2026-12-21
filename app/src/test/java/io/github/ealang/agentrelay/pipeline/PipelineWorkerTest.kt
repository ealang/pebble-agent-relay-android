package io.github.ealang.agentrelay.pipeline

import io.github.ealang.agentrelay.server.WatchRecording
import io.github.ealang.agentrelay.transcribe.FileTranscription
import io.github.ealang.agentrelay.transcribe.OpenAiFileTranscriber
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import io.github.ealang.agentrelay.dump.RecordingDumps
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Exercises the drain loop directly on the calling thread — the
 * HandlerThread is never started, so the single-writer rule holds.
 */
class PipelineWorkerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val silentLog = object : PipelineWorker.PipelineLog {
        override fun record(item: String, event: String, detail: String?) {}
    }

    private class FakeSender : PipelineWorker.TelegramSender {
        var sendResult: StepResult = StepResult.Success
        var reconcileResult: ReconcileResult = ReconcileResult.Delivered
        val sent = mutableListOf<String>()
        var markStoreOnSend: MessageStore? = null

        override fun send(item: MessageStore.Item, text: String): StepResult {
            sent += text
            if (sendResult is StepResult.Success) {
                // A real sender records the hand-off before reporting Success.
                markStoreOnSend?.writeProcessorState(
                    item,
                    PipelineWorker.PROCESSOR_TELEGRAM,
                    JSONObject().put("message_id", 1),
                )
            }
            return sendResult
        }

        override fun reconcile(item: MessageStore.Item): ReconcileResult = reconcileResult
    }

    private fun meta(receivedAt: Long = 1_700_000_000_000L, text: String = "hello") = Meta(
        text = text,
        recordedAtMs = receivedAt - 5_000,
        client = null,
        receivedAtMs = receivedAt,
    )

    private fun worker(
        store: MessageStore,
        sender: PipelineWorker.TelegramSender,
        transcribe: (File) -> FileTranscription = { error("unexpected transcription") },
    ) = PipelineWorker(store, silentLog, sender, transcribe) {}

    @Test
    fun `sends, reconciles delivered, deletes`() {
        val store = MessageStore(temp.root)
        val sender = FakeSender().apply { markStoreOnSend = store }
        store.enqueue(meta())

        val report = worker(store, sender).drain()

        assertEquals(listOf("hello"), sender.sent)
        assertEquals(1, report.completed)
        assertNull(report.blockedOn)
        assertEquals(0, store.pending().size)
    }

    @Test
    fun `pending reconciliation keeps the item but does not block the queue`() {
        val store = MessageStore(temp.root)
        val sender = FakeSender().apply {
            markStoreOnSend = store
            reconcileResult = ReconcileResult.Pending
        }
        store.enqueue(meta(1_700_000_000_000L, text = "first"))
        store.enqueue(meta(1_700_000_001_000L, text = "second"))

        val report = worker(store, sender).drain()

        // Both were sent — the unconfirmed first item did not stop the second.
        assertEquals(listOf("first", "second"), sender.sent)
        assertEquals(0, report.completed)
        assertNull(report.blockedOn)
        assertEquals(2, store.pending().size)

        // Once confirmation arrives, the next drain deletes without resending.
        sender.reconcileResult = ReconcileResult.Delivered
        val second = worker(store, sender).drain()
        assertEquals(2, second.completed)
        assertEquals(listOf("first", "second"), sender.sent)
        assertEquals(0, store.pending().size)
    }

    @Test
    fun `transient failure blocks the head and everything behind it`() {
        val store = MessageStore(temp.root)
        val sender = FakeSender().apply { sendResult = StepResult.Transient("offline") }
        store.enqueue(meta(1_700_000_000_000L, text = "first"))
        store.enqueue(meta(1_700_000_001_000L, text = "second"))

        val report = worker(store, sender).drain()

        assertEquals(listOf("first"), sender.sent)
        assertNotNull(report.blockedOn)
        assertTrue(report.blockedOn!!.contains("offline"))
        assertEquals(2, store.pending().size)
    }

    @Test
    fun `permanent failure moves the item to failed and the queue moves on`() {
        val store = MessageStore(temp.root)
        val sender = FakeSender().apply { sendResult = StepResult.Permanent("rejected") }
        store.enqueue(meta(1_700_000_000_000L, text = "first"))
        store.enqueue(meta(1_700_000_001_000L, text = "second"))

        val report = worker(store, sender).drain()

        assertEquals(listOf("first", "second"), sender.sent)
        assertEquals(2, report.newlyFailed)
        assertNull(report.blockedOn)
        assertEquals(0, store.pending().size)
        assertEquals(2, store.failed().size)
    }

    @Test
    fun `blank text completes quietly without a send`() {
        val store = MessageStore(temp.root)
        val sender = FakeSender().apply { markStoreOnSend = store }
        store.enqueue(meta(text = "   "))

        val report = worker(store, sender).drain()

        assertEquals(emptyList<String>(), sender.sent)
        assertEquals(0, report.completed)
        assertEquals(0, store.pending().size)
    }

    @Test
    fun `no speech logs and discards Index and watch recordings without blocking or counting a send`() {
        val store = MessageStore(temp.root)
        val skipped = listOf(false, true).map { watch ->
            val source = temp.newFile().apply { writeText("sample") }
            store.enqueue(meta(text = "").copy(watchAudio = watch), source)
        }
        store.enqueue(meta(text = "next"))
        val sender = FakeSender()
        val events = mutableListOf<Triple<String, String, String?>>()
        val log = object : PipelineWorker.PipelineLog {
            override fun record(item: String, event: String, detail: String?) {
                events += Triple(item, event, detail)
            }
        }
        val report = PipelineWorker(store, log, sender, { FileTranscription.NoSpeech }) {}.drain()
        assertEquals(listOf("next"), sender.sent)
        assertEquals(DrainReport(1, null, 0), report)
        for (item in skipped) {
            assertTrue(!item.dir.exists())
            assertEquals(listOf(Triple(item.name, "skipped", "no speech")), events.filter { it.first == item.name })
        }
        val restarted = MessageStore(temp.root)
        assertTrue(restarted.pending().isEmpty())
        assertTrue(restarted.failed().isEmpty())
    }

    @Test
    fun `failed reconciliation parks the item`() {
        val store = MessageStore(temp.root)
        val sender = FakeSender().apply {
            markStoreOnSend = store
            reconcileResult = ReconcileResult.Failed("gave up")
        }
        store.enqueue(meta())

        val report = worker(store, sender).drain()

        assertEquals(1, report.newlyFailed)
        assertEquals(1, store.failed().size)
    }

    @Test
    fun `a sender exception is a permanent failure, not a dead queue`() {
        val store = MessageStore(temp.root)
        val sender = object : PipelineWorker.TelegramSender {
            override fun send(item: MessageStore.Item, text: String): StepResult =
                throw IllegalStateException("boom")
            override fun reconcile(item: MessageStore.Item): ReconcileResult =
                ReconcileResult.Pending
        }
        store.enqueue(meta(1_700_000_000_000L))
        store.enqueue(meta(1_700_000_001_000L))

        val report = worker(store, sender).drain()

        assertEquals(2, report.newlyFailed)
        assertEquals(2, store.failed().size)
    }

    @Test
    fun `Telegram retries after restart reuse the saved transcript without audio`() {
        val store = MessageStore(temp.root)
        val file = temp.newFile().apply { writeText("sample") }
        store.enqueue(meta(text = ""), file)
        file.delete()
        val sender = FakeSender().apply { sendResult = StepResult.Transient("offline") }
        val restarted = MessageStore(temp.root)
        val report = worker(restarted, sender) {
            assertEquals("sample", it.readText())
            FileTranscription.Text("dictation")
        }.drain()
        assertNotNull(report.blockedOn)
        val next = MessageStore(temp.root)
        val item = next.pending().single()
        assertEquals(false, item.recording.exists())
        assertTrue(item.meta.recordingOnly)
        assertEquals("dictation", item.processorState(PipelineWorker.PROCESSOR_TRANSCRIPTION)?.getString("text"))
        sender.sendResult = StepResult.Success
        assertEquals(1, worker(next, sender).drain().completed)
        assertEquals(listOf("dictation", "dictation"), sender.sent)
    }

    @Test
    fun `temporary transcription failure blocks later text until retry`() {
        val store = MessageStore(temp.root)
        store.enqueue(meta(text = ""), temp.newFile().apply { writeText("audio") })
        store.enqueue(meta(text = "second"))
        val sender = FakeSender()
        assertNotNull(worker(store, sender) { FileTranscription.Retry("network") }.drain().blockedOn)
        assertTrue(sender.sent.isEmpty())
        assertEquals("audio", store.pending().first().recording.readText())
        val report = worker(store, sender) { FileTranscription.Text("first") }.drain()
        assertEquals(2, report.completed)
        assertEquals(listOf("first", "second"), sender.sent)
    }

    @Test
    fun `setup failure parks only the recording and manual retry can recover it`() {
        val store = MessageStore(temp.root)
        store.enqueue(meta(text = ""), temp.newFile().apply { writeText("audio") })
        store.enqueue(meta(text = "text"))
        val sender = FakeSender()
        val report = worker(store, sender) { FileTranscription.Failed("missing key") }.drain()
        assertEquals(1, report.newlyFailed)
        assertEquals(listOf("text"), sender.sent)
        val next = MessageStore(temp.root)
        next.retry(next.failed().single())
        worker(next, sender) {
            assertEquals("audio", it.readText())
            FileTranscription.Text("recovered")
        }.drain()
        assertEquals(listOf("text", "recovered"), sender.sent)
        assertTrue(next.pending().isEmpty())
    }

    @Test
    fun `restart after checkpoint but before audio cleanup uses text then waits for Telegram`() {
        val store = MessageStore(temp.root)
        val item = store.enqueue(meta(text = ""), temp.newFile().apply { writeText("audio") })
        store.writeProcessorState(item, PipelineWorker.PROCESSOR_TRANSCRIPTION, JSONObject().put("text", "saved"))
        val sender = FakeSender().apply {
            markStoreOnSend = store
            reconcileResult = ReconcileResult.Pending
        }
        worker(MessageStore(temp.root), sender).drain()
        assertEquals(false, item.recording.exists())
        assertTrue(item.hasProcessorState(PipelineWorker.PROCESSOR_TRANSCRIPTION))
        assertTrue(item.hasProcessorState(PipelineWorker.PROCESSOR_TELEGRAM))
        sender.reconcileResult = ReconcileResult.Delivered
        assertEquals(1, worker(MessageStore(temp.root), sender).drain().completed)
        assertEquals(listOf("saved"), sender.sent)
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `unreadable stage result does not repeat a paid request or send`() {
        val store = MessageStore(temp.root)
        val item = store.enqueue(meta(text = ""), temp.newFile().apply { writeText("audio") })
        File(item.dir, "transcription.json").writeText("{")
        val sender = FakeSender()
        assertEquals(1, worker(store, sender).drain().newlyFailed)
        assertTrue(sender.sent.isEmpty())
        assertTrue(store.failed().single().recording.exists())
    }

    @Test
    fun `Telegram failure and manual retry reuse the transcription stage`() {
        val store = MessageStore(temp.root)
        store.enqueue(meta(text = ""), temp.newFile().apply { writeText("sample") })
        val sender = FakeSender().apply { sendResult = StepResult.Permanent("failed") }
        worker(store, sender) { FileTranscription.Text("saved") }.drain()
        store.retry(store.failed().single())
        sender.sendResult = StepResult.Success
        assertEquals(1, worker(store, sender).drain().completed)
        assertEquals(listOf("saved", "saved"), sender.sent)
    }

    @Test
    fun `failure to commit transcript retains audio and never sends uncheckpointed text`() {
        val store = MessageStore(temp.root)
        val item = store.enqueue(meta(text = ""), temp.newFile().apply { writeText("audio") })
        // A directory in place of the temporary file forces a real disk write failure.
        assertTrue(File(item.dir, "transcription.json.part").mkdir())
        val sender = FakeSender()
        val report = worker(store, sender) { FileTranscription.Text("unsaved") }.drain()
        assertEquals(1, report.newlyFailed)
        assertTrue(sender.sent.isEmpty())
        val failed = store.failed().single()
        assertEquals("audio", failed.recording.readText())
        assertEquals(false, failed.hasProcessorState(PipelineWorker.PROCESSOR_TRANSCRIPTION))
    }

    @Test
    fun `queued Index audio exports once after successful transcription and not on Telegram retry`() {
        val bytes = ByteArray(8192) { it.toByte() }
        val store = MessageStore(temp.root)
        val original = meta(text = "").copy(dumpSession = "capture")
        store.enqueue(original, temp.newFile().apply { writeBytes(bytes) })
        val sender = FakeSender().apply { sendResult = StepResult.Transient("wait") }
        val saved = mutableListOf<String>()
        val dumps = RecordingDumps(temp.newFolder(), { "capture" }, Executor { it.run() }, { sample ->
            saved += sample.name
            assertEquals("words", sample.text)
            assertTrue(bytes.contentEquals(ByteArrayOutputStream().also(sample::writeAudio).toByteArray()))
        }, {})
        var attempts = 0
        val worker = PipelineWorker(store, silentLog, sender, {
            if (++attempts == 1) FileTranscription.Retry("wait") else FileTranscription.Text("words")
        }, dumps) {}
        worker.drain()
        assertTrue(saved.isEmpty())
        worker.drain()
        assertEquals(false, store.pending().single().recording.exists())
        sender.sendResult = StepResult.Success
        assertEquals(1, worker.drain().completed)
        assertEquals(2, attempts)
        assertEquals(listOf(original.recordedAtMs.toString() + "_index_openai-file"), saved)
    }

    @Test
    fun `deferred WAV survives restart and file retry then reuses its checkpoint on Telegram retry`() {
        val original = meta(text = "").copy(client = "pebble-watch", watchAudio = true, dumpSession = "capture")
        val audio = WatchRecording(temp.root).use { recording ->
            recording.append(ByteArray(3200) { it.toByte() })
            val wav = recording.seal()!!
            MessageStore(temp.root).enqueueOnce(original, wav)
            wav.readBytes()
        }
        val sender = FakeSender().apply { sendResult = StepResult.Transient("wait") }
        val samples = mutableListOf<String>()
        val dumps = RecordingDumps(temp.newFolder(), { "capture" }, Executor { it.run() }, { sample ->
            samples += sample.name
            assertEquals("complete", sample.text)
            assertTrue(sample.wav)
            assertTrue(audio.contentEquals(ByteArrayOutputStream().also(sample::writeAudio).toByteArray()))
        }, {})
        MockWebServer().use { cloud ->
            cloud.enqueue(MockResponse().setResponseCode(503))
            cloud.enqueue(MockResponse().setBody("""{"text":"complete"}"""))
            val uploader = OpenAiFileTranscriber(OkHttpClient(), cloud.url("/file").toString())
            fun restart(): PipelineWorker {
                val store = MessageStore(temp.root)
                return PipelineWorker(store, silentLog, sender, {
                    uploader.transcribe(it, "test-key", "file-model")
                }, dumps) {}
            }
            assertNotNull(restart().drain().blockedOn)
            val item = MessageStore(temp.root).pending().single()
            assertTrue(item.meta.watchAudio && item.meta.recordingOnly)
            assertTrue(audio.contentEquals(item.recording.readBytes()))
            assertTrue(sender.sent.isEmpty() && samples.isEmpty())

            assertNotNull(restart().drain().blockedOn)
            assertTrue(!item.recording.exists())
            assertEquals("complete", item.processorState("transcription")!!.getString("text"))
            assertEquals(listOf("${original.recordedAtMs}_pebble_openai-file"), samples)
            assertEquals(2, cloud.requestCount)
            repeat(2) {
                val form = cloud.takeRequest().body.readByteArray().toString(Charsets.ISO_8859_1)
                assertTrue("recording.wav" in form && "audio/wav" in form && "file-model" in form)
                assertTrue(audio.toString(Charsets.ISO_8859_1) in form)
            }
            sender.sendResult = StepResult.Success
            assertEquals(1, worker(MessageStore(temp.root), sender).drain().completed)
            assertEquals(listOf("complete", "complete"), sender.sent)
            assertEquals(2, cloud.requestCount)
            assertEquals(1, samples.size)
            assertTrue(MessageStore(temp.root).pending().isEmpty())
        }
    }
}

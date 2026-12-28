package io.github.ealang.agentrelay.telegram

import io.github.ealang.agentrelay.pipeline.MessageStore
import io.github.ealang.agentrelay.pipeline.Meta
import io.github.ealang.agentrelay.pipeline.PipelineWorker
import io.github.ealang.agentrelay.telegram.TelegramEngine.SendState
import io.github.ealang.agentrelay.transcribe.FileTranscription
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real queue and delivery code, with a controllable stand-in for TDLib's persistent outbox. */
class TelegramDeliveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val sent = mutableListOf<Pair<Long, String>>()
    private val checked = mutableListOf<Long>()
    private val resent = mutableListOf<Long>()
    private var chat: Long? = 7L
    private var signature = "sig"
    private val states = mutableMapOf<Long, SendState>()
    private var reject = false
    private var transcriptions = 0
    private val longText = "a".repeat(4096) + "b".repeat(4096) + "end"

    private val outbox = object : TelegramOutbox {
        override fun sendText(chatId: Long, text: String, onOutcome: (Long?, String?) -> Unit) {
            if (reject) return onOutcome(null, "not connected")
            sent += chatId to text
            onOutcome(sent.size.toLong(), null)
        }

        override fun checkSend(chatId: Long, messageId: Long, onOutcome: (SendState) -> Unit) {
            checked += messageId
            onOutcome(states[messageId] ?: SendState.Pending)
        }

        override fun resend(chatId: Long, messageId: Long, onOutcome: (Long?, String?) -> Unit) {
            resent += messageId
            onOutcome(100L + messageId, null)
        }
    }

    // Recreate both the worker and the store on each pass to exercise restart recovery.
    private fun drain() = MessageStore(temp.root).let { store ->
        val log = object : PipelineWorker.PipelineLog {
            override fun record(item: String, event: String, detail: String?) {}
        }
        val sender = TelegramDelivery(store, outbox, { chat }, { signature })
        PipelineWorker(store, log, sender, {
            transcriptions++
            FileTranscription.Text(longText)
        }) {}.drain()
    }

    @Test
    fun `parts wait for confirmation and retain their original destination and signature`() {
        val store = MessageStore(temp.root)
        store.enqueue(Meta(longText, 1, null, 1))
        store.enqueue(Meta("later", 2, null, 2))
        assertNotNull(drain().blockedOn)
        chat = 8L
        signature = "edited"
        states[1] = SendState.Unknown
        assertNotNull(drain().blockedOn)
        assertEquals(listOf(7L to "a".repeat(4096)), sent)

        states[1] = SendState.Delivered
        reject = true
        assertNotNull(drain().blockedOn)
        reject = false
        assertNotNull(drain().blockedOn)
        assertEquals(7L to "b".repeat(4096), sent.last())
        states[2] = SendState.Delivered
        assertEquals(0, drain().completed)
        assertEquals(listOf(7L to "end\nsig", 8L to "later\nedited"), sent.drop(2))

        states[3] = SendState.Delivered
        states[4] = SendState.Delivered
        assertEquals(2, drain().completed)
        assertEquals(4, sent.size)
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `retry a middle part using the replacement ID without repeating transcription`() {
        val store = MessageStore(temp.root)
        val audio = temp.newFile().apply { writeText("sample") }
        store.enqueue(Meta("", 1, null, 1, watchAudio = true), audio)
        drain()
        states[1] = SendState.Delivered
        drain()
        states[2] = SendState.Failed("temporary", canRetry = true)
        drain()
        assertEquals(listOf(2L), resent)
        assertEquals(2, sent.size)
        states[102] = SendState.Delivered
        states[3] = SendState.Delivered
        assertEquals(1, drain().completed)
        assertEquals(listOf(1L, 2L, 102L, 3L), checked)
        assertEquals(longText + "\nsig", sent.joinToString("") { it.second })
        assertEquals(1, transcriptions)
    }

    @Test
    fun `a permanent failure parks the whole item without sending the tail`() {
        val store = MessageStore(temp.root)
        store.enqueue(Meta(longText, 1, null, 1))
        drain()
        states[1] = SendState.Failed("rejected", canRetry = false)
        assertEquals(1, drain().newlyFailed)
        assertEquals(longText, store.failed().single().meta.text)
        assertEquals(1, sent.size)
        assertTrue(resent.isEmpty())
    }

    @Test
    fun `existing single-message checkpoints only reconcile`() {
        val store = MessageStore(temp.root)
        val item = store.enqueue(Meta("original", 1, null, 1))
        store.writeProcessorState(item, PipelineWorker.PROCESSOR_TELEGRAM,
            JSONObject().put("chatId", 7L).put("messageId", 11L))
        states[11] = SendState.Delivered
        assertEquals(1, drain().completed)
        assertTrue(sent.isEmpty())
    }
}

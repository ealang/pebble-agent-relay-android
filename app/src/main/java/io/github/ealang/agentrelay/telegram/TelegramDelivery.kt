package io.github.ealang.agentrelay.telegram

import io.github.ealang.agentrelay.pipeline.MessageStore
import io.github.ealang.agentrelay.pipeline.PipelineWorker
import io.github.ealang.agentrelay.pipeline.ReconcileResult
import io.github.ealang.agentrelay.pipeline.StepResult
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The asynchronous TDLib calls used by the worker. */
interface TelegramOutbox {
    fun sendText(chatId: Long, text: String, onOutcome: (messageId: Long?, problem: String?) -> Unit)
    fun checkSend(chatId: Long, messageId: Long, onOutcome: (TelegramEngine.SendState) -> Unit)
    fun resend(chatId: Long, messageId: Long, onOutcome: (newMessageId: Long?, problem: String?) -> Unit)
}

/**
 * One queue item may require several Telegram messages. Keep only one part
 * in flight. A nonfinal checkpoint pins the destination and signature and
 * tells the next drain where to resume after the outbox confirms that part.
 * Final handoffs keep the original single-message checkpoint format.
 */
class TelegramDelivery(
    private val store: MessageStore,
    private val outbox: TelegramOutbox,
    private val currentChat: () -> Long?,
    private val currentSignature: () -> String,
) : PipelineWorker.TelegramSender {

    override fun send(item: MessageStore.Item, text: String): StepResult {
        val chatId: Long
        val signature: String
        val offset: Int
        if (item.hasProcessorState(PipelineWorker.PROCESSOR_TELEGRAM)) {
            val state = item.processorState(PipelineWorker.PROCESSOR_TELEGRAM)
                ?: return StepResult.Permanent("Unreadable Telegram checkpoint")
            chatId = state.getLong("chatId")
            signature = state.getString("signature")
            offset = state.getInt(PipelineWorker.NEXT_OFFSET)
            if (offset !in 1 until text.length || text[offset].isLowSurrogate()) {
                return StepResult.Permanent("Invalid Telegram part offset")
            }
            when (val result = check(item, state)) {
                ReconcileResult.Delivered -> Unit
                ReconcileResult.Pending -> return waitingForPart()
                is ReconcileResult.Failed -> return StepResult.Permanent(result.why)
            }
        } else {
            // Settings can still redirect a queued item until the first handoff.
            chatId = currentChat()
                ?: return StepResult.Transient("no Telegram chat id is set — save one in the app")
            signature = currentSignature()
            offset = 0
        }
        val part = TelegramPart.next(text, offset, signature)
            ?: return StepResult.Permanent("Telegram signature is too long")

        var messageId: Long? = null
        var problem: String? = null
        val latch = CountDownLatch(1)
        outbox.sendText(chatId, part.text) { id, why ->
            messageId = id
            problem = why
            latch.countDown()
        }
        if (!latch.await(ANSWER_TIMEOUT_S, TimeUnit.SECONDS)) {
            // No local ID was returned. Keep the previous part's checkpoint.
            return StepResult.Transient("Telegram did not answer")
        }
        val id = messageId
            ?: return StepResult.Transient(problem ?: "Telegram send failed")

        val state = JSONObject().put("chatId", chatId)
        if (part.nextOffset != null) {
            state.put(PipelineWorker.NEXT_OFFSET, part.nextOffset).put("signature", signature)
        }
        checkpoint(item, state, id)
        return if (part.nextOffset == null) StepResult.Success else waitingForPart()
    }

    // The delivery event wakes the worker; the retry timer covers a missed event.
    private fun waitingForPart() = StepResult.Transient("waiting for Telegram part confirmation")

    private fun checkpoint(item: MessageStore.Item, state: JSONObject, id: Long) {
        state.put("messageId", id).put("handedOffAtMs", System.currentTimeMillis())
        store.writeProcessorState(item, PipelineWorker.PROCESSOR_TELEGRAM, state)
    }

    /**
     * Ask TDLib what became of a handed-off item. Worker thread, blocking
     * like [send]. The recorded id is the *temporary* one; on success TDLib
     * reassigns it, so GetMessage answering "not found" means delivered —
     * exactly the trace a missed UpdateMessageSendSucceeded leaves behind.
     * A retryable failure is resent here (ResendMessages retries the same
     * message, so it cannot duplicate) and the replacement id recorded;
     * everything unclear is Pending, which costs nothing but another look.
     */
    override fun reconcile(item: MessageStore.Item): ReconcileResult {
        val state = item.processorState(PipelineWorker.PROCESSOR_TELEGRAM)
            ?: return ReconcileResult.Failed("Unreadable Telegram checkpoint")
        return check(item, state)
    }

    private fun check(item: MessageStore.Item, state: JSONObject): ReconcileResult {
        val chatId = state.optLong("chatId")
        val messageId = state.optLong("messageId")
        if (chatId == 0L || messageId == 0L) return ReconcileResult.Failed("Invalid Telegram checkpoint")

        var outcome: TelegramEngine.SendState = TelegramEngine.SendState.Unknown
        val latch = CountDownLatch(1)
        outbox.checkSend(chatId, messageId) { answer ->
            outcome = answer
            latch.countDown()
        }
        if (!latch.await(ANSWER_TIMEOUT_S, TimeUnit.SECONDS)) {
            return ReconcileResult.Pending
        }

        return when (val seen = outcome) {
            is TelegramEngine.SendState.Delivered -> ReconcileResult.Delivered
            is TelegramEngine.SendState.Pending,
            is TelegramEngine.SendState.Unknown,
            -> ReconcileResult.Pending

            is TelegramEngine.SendState.Failed -> {
                if (!seen.canRetry) return ReconcileResult.Failed(seen.reason)
                resend(item, state, seen.reason)
            }
        }
    }

    /** TDLib gave up but says a retry can work: resend and record the new id. */
    private fun resend(
        item: MessageStore.Item,
        state: JSONObject,
        reason: String,
    ): ReconcileResult {
        var newId: Long? = null
        var problem: String? = null
        val latch = CountDownLatch(1)
        outbox.resend(state.getLong("chatId"), state.getLong("messageId")) { id, why ->
            newId = id
            problem = why
            latch.countDown()
        }
        if (!latch.await(ANSWER_TIMEOUT_S, TimeUnit.SECONDS)) {
            return ReconcileResult.Pending
        }
        val id = newId
        // A refused resend on a message TDLib already gave up on is terminal:
        // nothing left in the outbox will ever move this item again.
            ?: return ReconcileResult.Failed("$reason; resend refused: ${problem ?: "no answer"}")

        checkpoint(item, state, id)
        return ReconcileResult.Pending
    }

    companion object {
        /** Generous — the answer is a local round-trip into TDLib, not the network. */
        private const val ANSWER_TIMEOUT_S = 20L
    }
}

package io.github.ealang.agentrelay.pipeline

import org.json.JSONObject

/**
 * The facts of one webhook receipt — everything `meta.json` holds. No
 * processing state: that lives in the marker files next to it.
 */
data class Meta(
    /** Original text from the sender, empty for a recording-only payload. */
    val text: String,
    /** Epoch milliseconds, as the sender reported it. 0 when absent. */
    val recordedAtMs: Long,
    /** Caller name, when the sender identified itself. */
    val client: String?,
    /** Epoch milliseconds when we received it. */
    val receivedAtMs: Long,
    val recordingOnly: Boolean = false,
    val deliveryId: String? = null,
    /** Opt-in generation when this audio was received, never a folder or credential. */
    val dumpSession: String? = null,
    /** Set internally for deferred watch audio, never inferred from a caller-supplied name. */
    val watchAudio: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("text", text)
        .put("recorded_at_ms", recordedAtMs)
        .put("client", client ?: JSONObject.NULL)
        .put("received_at_ms", receivedAtMs)
        .put("recording_only", recordingOnly)
        .put("delivery_id", deliveryId)
        .put("dump_session", dumpSession)
        .put("watch_audio", watchAudio)

    companion object {
        fun fromJson(json: JSONObject): Meta = Meta(
            text = json.optString("text"),
            recordedAtMs = json.optLong("recorded_at_ms"),
            client = json.stringOrNull("client"),
            receivedAtMs = json.optLong("received_at_ms"),
            recordingOnly = json.optBoolean("recording_only"),
            deliveryId = json.stringOrNull("delivery_id"),
            dumpSession = json.stringOrNull("dump_session"),
            watchAudio = json.optBoolean("watch_audio"),
        )
    }
}

/**
 * Read a string field that may be an explicit JSON null. Android's org.json
 * differs from the desktop library here: `optString` on `JSONObject.NULL`
 * returns the *string* "null" on the device (desktop returns ""). `isNull`
 * first is the only read that behaves the same on both.
 */
internal fun JSONObject.stringOrNull(name: String): String? =
    if (isNull(name)) null else optString(name).ifBlank { null }

package io.github.ealang.agentrelay.transcribe

/**
 * One recording being turned into text as it arrives. Whatever does the
 * work (a cloud service now, possibly a local model later) sits behind
 * this, so the audio stream knows nothing about it.
 *
 * A transcriber reports through its [Listener], from any thread, and ends
 * with exactly one of [Listener.onDone] or [Listener.onError] unless it is
 * cancelled first, after which it says nothing more.
 */
interface Transcriber {
    /** More of the recording: 16 kHz mono 16-bit little-endian PCM. */
    fun audio(pcm: ByteArray)

    /** The recording is over; the final text follows through the listener. */
    fun finish()

    /** Discard the recording. */
    fun cancel()

    interface Listener {
        /** Append this piece to the live preview, including any spaces. */
        fun onDelta(text: String)

        /** The final text. */
        fun onDone(text: String)

        /** A sentence for the watch's screen. */
        fun onError(message: String)
    }
}

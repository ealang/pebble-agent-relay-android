package io.github.ealang.agentrelay.transcribe

import io.github.ealang.agentrelay.server.WatchRecording
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONException
import org.json.JSONObject

sealed interface FileTranscription {
    data object NoSpeech : FileTranscription
    data class Text(val value: String) : FileTranscription
    data class Retry(val reason: String) : FileTranscription
    data class Failed(val reason: String) : FileTranscription
}

/** A synchronous upload on the pipeline thread, never on the webhook or UI thread. */
class OpenAiFileTranscriber(
    client: OkHttpClient,
    private val url: String = "https://api.openai.com/v1/audio/transcriptions",
) {
    private val http = client.newBuilder()
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .build()

    fun transcribe(file: File, key: String, model: String): FileTranscription {
        if (key.isBlank()) return FileTranscription.Failed("OpenAI key not set")
        if (key.any { it !in '!'..'~' }) return FileTranscription.Failed("Invalid OpenAI key")
        if (!file.isFile || file.length() == 0L) return FileTranscription.Failed("Missing recording")

        val wav = file.extension == "wav"
        val name = if (wav) "recording.wav" else "recording.m4a"
        val mime = if (wav) "audio/wav" else "audio/mp4"
        val pcmBytes = file.length() - WatchRecording.HEADER_SIZE
        if (!wav || pcmBytes <= PART_BYTES) {
            return upload(file.asRequestBody(mime.toMediaType()), name, key, model)
        }

        // Only the watch produces WAVs. Keep the queued original intact and
        // expose one range at a time as an independent WAV, without copying it.
        if (pcmBytes % 2 != 0L) return FileTranscription.Failed("Incomplete watch audio")
        val words = mutableListOf<String>()
        var offset = 0L
        while (offset < pcmBytes) {
            val remaining = pcmBytes - offset
            // Balance parts so even a recording just over the limit has no tiny tail.
            val parts = (remaining + PART_BYTES - 1) / PART_BYTES
            val size = ((remaining / 2 + parts - 1) / parts) * 2
            val part = WatchPart(file, offset, size)
            when (val result = upload(part, name, key, model)) {
                is FileTranscription.Text -> words += result.value
                FileTranscription.NoSpeech -> Unit
                else -> return result // Never deliver a prefix.
            }
            offset += size
        }
        return if (words.isEmpty()) FileTranscription.NoSpeech else FileTranscription.Text(words.joinToString(" "))
    }

    private class WatchPart(val file: File, val offset: Long, val size: Long) : RequestBody() {
        override fun contentType() = "audio/wav".toMediaType()
        override fun contentLength() = WatchRecording.HEADER_SIZE + size
        override fun writeTo(sink: BufferedSink) {
            sink.write(WatchRecording.header(size))
            file.inputStream().use { input ->
                input.channel.position(WatchRecording.HEADER_SIZE + offset)
                sink.write(input.source(), size)
            }
        }
    }

    private fun upload(audio: RequestBody, name: String, key: String, model: String): FileTranscription {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("file", name, audio)
            .build()
        val request = Request.Builder().url(url).header("Authorization", "Bearer $key")
            .post(body).build()

        // Log neither request contents nor error bodies (which may echo credentials).
        return try {
            http.newCall(request).execute().use { response ->
                val status = "OpenAI transcription: HTTP " + response.code
                when (response.code) {
                    200 -> {
                        val json = JSONObject(response.body!!.string())
                        // Silence can come back with a blank or absent transcript.
                        // An explicit provider error or malformed payload is not silence.
                        val text = json.opt("text")
                        when {
                            !json.isNull("error") -> FileTranscription.Failed("OpenAI transcription error")
                            json.isNull("text") -> FileTranscription.NoSpeech
                            text !is String -> FileTranscription.Failed("Invalid OpenAI transcription response")
                            text.isBlank() -> FileTranscription.NoSpeech
                            else -> FileTranscription.Text(text.trim())
                        }
                    }
                    429 -> {
                        val quota = runCatching {
                            JSONObject(response.body!!.string()).optJSONObject("error")
                                ?.optString("code") == "insufficient_quota"
                        }.getOrDefault(false)
                        if (quota) FileTranscription.Failed("OpenAI quota exhausted")
                        else FileTranscription.Retry(status)
                    }
                    408, in 500..599 -> FileTranscription.Retry(status)
                    else -> FileTranscription.Failed(status)
                }
            }
        } catch (_: IOException) {
            FileTranscription.Retry("OpenAI transcription: network error")
        } catch (_: JSONException) {
            FileTranscription.Failed("Invalid OpenAI transcription response")
        }
    }

    companion object {
        // Leave room for WAV and multipart headers under the 25 MB upload limit.
        private const val PART_BYTES = 24_000_000L
        const val DEFAULT_MODEL = "gpt-transcribe"
    }
}

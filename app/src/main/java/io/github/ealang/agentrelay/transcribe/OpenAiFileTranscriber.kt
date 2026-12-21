package io.github.ealang.agentrelay.transcribe

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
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
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("file", name, file.asRequestBody(mime.toMediaType()))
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
        const val DEFAULT_MODEL = "gpt-transcribe"
    }
}

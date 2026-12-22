package dev.vynkor.agent.agent

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import org.json.JSONObject

/** Why a provider call failed, in the terms the user can act on. */
class VoiceException(val kind: Kind, detail: String = "", cause: Throwable? = null) :
    IOException(detail, cause) {
    enum class Kind { BAD_KEY, NO_CREDIT, BUSY, REJECTED, NETWORK }

    /** The provider's own words, if it sent any. */
    val detail: String get() = message.orEmpty()
}

/** Blocking speech calls to one provider. Call on Dispatchers.IO. */
class VoiceClient(private val account: VoiceAccount) {

    data class Request(val url: String, val headers: Map<String, String>, val body: ByteArray)

    /** [wav] is 16-bit mono PCM; the caller keeps it within the provider's limit. */
    fun transcribe(wav: ByteArray): String {
        val reply = String(send(transcribeRequest(wav), MAX_TEXT_BYTES), Charsets.UTF_8)
        return runCatching { JSONObject(reply).getString("text").trim() }
            .getOrElse { throw VoiceException(VoiceException.Kind.REJECTED, "unexpected reply", it) }
    }

    /** Playable audio of [text], at most [VoiceProvider.maxSpeechChars] long. */
    fun speak(text: String): ByteArray {
        val audio = send(speakRequest(text), MAX_AUDIO_BYTES)
        if (audio.isEmpty()) throw VoiceException(VoiceException.Kind.REJECTED, "empty audio")
        return WavFile.repaired(audio)
    }

    internal fun transcribeRequest(wav: ByteArray): Request {
        val form = Multipart()
        val path = when (account.provider.api) {
            VoiceApi.OPENAI -> {
                form.field("model", account.sttModel)
                "/audio/transcriptions"
            }
            VoiceApi.DEEPSEEK -> "/tools/asr"
            VoiceApi.ELEVENLABS -> {
                form.field("model_id", account.sttModel)
                form.field("tag_audio_events", "false")
                "/speech-to-text"
            }
        }
        form.file("file", "speech.wav", "audio/wav", wav)
        return request(path, form.contentType, form.finish())
    }

    internal fun speakRequest(text: String): Request {
        val json = JSONObject()
        val path = when (account.provider.api) {
            VoiceApi.OPENAI -> {
                json.put("model", account.ttsModel).put("input", text).put("voice", account.voice)
                    .put("response_format", account.provider.audioFormat)
                "/audio/speech"
            }
            VoiceApi.DEEPSEEK -> {
                json.put("text", text).put("voice_id", account.voice)
                "/tools/tts"
            }
            VoiceApi.ELEVENLABS -> {
                json.put("text", text).put("model_id", account.ttsModel)
                "/text-to-speech/" + URLEncoder.encode(account.voice, "UTF-8")
            }
        }
        return request(path, "application/json", json.toString().toByteArray())
    }

    private fun request(path: String, contentType: String, body: ByteArray): Request {
        val headers = mutableMapOf("Content-Type" to contentType)
        if (account.key.isNotBlank()) {
            if (account.provider.api == VoiceApi.ELEVENLABS) headers["xi-api-key"] = account.key
            else headers["Authorization"] = "Bearer ${account.key}"
        }
        return Request(account.baseUrl.trim().trimEnd('/') + path, headers, body)
    }

    private fun send(request: Request, maxBytes: Int): ByteArray {
        if (!VoiceUrl.isAllowed(account.baseUrl)) {
            throw VoiceException(VoiceException.Kind.REJECTED, "address not allowed")
        }
        val conn = URL(request.url).openConnection() as HttpURLConnection
        try {
            // a redirect would carry the key to another host
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.requestMethod = "POST"
            conn.doOutput = true
            request.headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }
            conn.outputStream.use { it.write(request.body) }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_OK) return conn.inputStream.use { it.readCapped(maxBytes) }
            val body = conn.errorStream?.use { String(it.readCapped(MAX_TEXT_BYTES), Charsets.UTF_8) }.orEmpty()
            throw VoiceException(kindOf(code), errorText(body).ifBlank { "HTTP $code" })
        } catch (e: VoiceException) {
            throw e
        } catch (e: IOException) {
            throw VoiceException(VoiceException.Kind.NETWORK, cause = e)
        } catch (e: IllegalArgumentException) {
            // a pasted key with a line break is not a valid header value
            throw VoiceException(VoiceException.Kind.BAD_KEY, cause = e)
        } finally {
            conn.disconnect()
        }
    }

    private fun java.io.InputStream.readCapped(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = read(buffer)
            if (read < 0) return out.toByteArray()
            if (out.size() + read > max) throw VoiceException(VoiceException.Kind.REJECTED, "reply too large")
            out.write(buffer, 0, read)
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val MAX_TEXT_BYTES = 1024 * 1024
        private const val MAX_AUDIO_BYTES = 48 * 1024 * 1024
        private const val MAX_ERROR_CHARS = 160

        internal fun kindOf(code: Int): VoiceException.Kind = when (code) {
            401, 403 -> VoiceException.Kind.BAD_KEY
            402 -> VoiceException.Kind.NO_CREDIT
            408, 429, in 500..599 -> VoiceException.Kind.BUSY
            else -> VoiceException.Kind.REJECTED
        }

        /** Providers nest the message differently: `error.message`, `error`, `detail.message`, `message`. */
        internal fun errorText(body: String): String {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return ""
            val text = listOf("error", "detail").firstNotNullOfOrNull { name ->
                json.optJSONObject(name)?.optString("message")?.ifBlank { null }
                    ?: (json.opt(name) as? String)?.ifBlank { null }
            } ?: json.optString("message")
            return text.replace(Regex("\\s+"), " ").trim().take(MAX_ERROR_CHARS)
        }
    }

    private class Multipart {
        private val boundary = "vynkor-${UUID.randomUUID()}"
        private val out = java.io.ByteArrayOutputStream()
        val contentType = "multipart/form-data; boundary=$boundary"

        fun field(name: String, value: String) {
            text("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
        }

        fun file(name: String, fileName: String, type: String, bytes: ByteArray) {
            text("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$fileName\"\r\n")
            text("Content-Type: $type\r\n\r\n")
            out.write(bytes)
            text("\r\n")
        }

        fun finish(): ByteArray {
            text("--$boundary--\r\n")
            return out.toByteArray()
        }

        private fun text(value: String) = out.write(value.toByteArray())
    }
}

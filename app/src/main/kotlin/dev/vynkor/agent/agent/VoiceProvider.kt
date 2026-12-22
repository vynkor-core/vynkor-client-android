package dev.vynkor.agent.agent

/** The wire format a speech provider talks. */
enum class VoiceApi {
    /** `POST /audio/transcriptions` and `/audio/speech`: OpenAI, Groq and most self-hosted servers. */
    OPENAI,

    /** `POST /v1/tools/asr` and `/v1/tools/tts`: no model field, `voice_id` instead of `voice`. */
    DEEPSEEK,

    /** `xi-api-key` header, the voice id is part of the path. */
    ELEVENLABS,
}

/**
 * A speech provider the user can plug in with their own key. Limits and
 * defaults come from each provider's API docs (checked 2026-12-22); models
 * stay editable because providers retire them.
 */
enum class VoiceProvider(
    val id: String,
    val title: String,
    val api: VoiceApi,
    val baseUrl: String,
    val sttModel: String = "",
    val ttsModel: String = "",
    val voice: String = "",
    val recognizes: Boolean = true,
    val speaks: Boolean = true,
    /** False when the provider's voices do not read Russian. */
    val speaksRussian: Boolean = true,
    val maxAudioSeconds: Int = 600,
    val maxSpeechChars: Int = 4000,
    val audioFormat: String = "mp3",
    val keysUrl: String = "",
) {
    DEEPSEEK(
        id = "deepseek",
        title = "DeepSeek",
        api = VoiceApi.DEEPSEEK,
        baseUrl = "https://api.deepseek.com/v1",
        voice = "stella",
        speaksRussian = false,
        maxAudioSeconds = 110, // the documented cap is 120
        audioFormat = "wav",
        keysUrl = "https://platform.deepseek.com/api_keys",
    ),

    // recognition only: every /audio/speech model shuts down on 2027-01-06
    OPENAI(
        id = "openai",
        title = "OpenAI",
        api = VoiceApi.OPENAI,
        baseUrl = "https://api.openai.com/v1",
        sttModel = "gpt-transcribe",
        speaks = false,
        keysUrl = "https://platform.openai.com/api-keys",
    ),
    GROQ(
        id = "groq",
        title = "Groq",
        api = VoiceApi.OPENAI,
        baseUrl = "https://api.groq.com/openai/v1",
        sttModel = "whisper-large-v3-turbo",
        ttsModel = "canopylabs/orpheus-v1-english",
        voice = "hannah",
        speaksRussian = false,
        maxSpeechChars = 200,
        audioFormat = "wav",
        keysUrl = "https://console.groq.com/keys",
    ),
    ELEVENLABS(
        id = "elevenlabs",
        title = "ElevenLabs",
        api = VoiceApi.ELEVENLABS,
        baseUrl = "https://api.elevenlabs.io/v1",
        sttModel = "scribe_v3",
        ttsModel = "eleven_multilingual_v2",
        keysUrl = "https://elevenlabs.io/app/settings/api-keys",
    ),
    CUSTOM(
        id = "custom",
        title = "",
        api = VoiceApi.OPENAI,
        baseUrl = "",
        sttModel = "whisper-1",
        ttsModel = "tts-1",
        voice = "alloy",
    ),
    ;

    /** DeepSeek picks the model itself. */
    val hasModels: Boolean get() = api != VoiceApi.DEEPSEEK

    companion object {
        fun byId(id: String?): VoiceProvider? = entries.firstOrNull { it.id == id }
    }
}

/** One provider as the user set it up. Holds a secret, so [toString] must not print it. */
data class VoiceAccount(
    val provider: VoiceProvider,
    val key: String = "",
    val baseUrl: String = provider.baseUrl,
    val sttModel: String = provider.sttModel,
    val ttsModel: String = provider.ttsModel,
    val voice: String = provider.voice,
) {
    val canRecognize: Boolean
        get() = provider.recognizes && isReachable && (!provider.hasModels || sttModel.isNotBlank())

    val canSpeak: Boolean
        get() = provider.speaks && isReachable && voice.isNotBlank() &&
            (!provider.hasModels || ttsModel.isNotBlank())

    /** A self-hosted server may need no key; the named providers always do. */
    private val isReachable: Boolean
        get() = VoiceUrl.isAllowed(baseUrl) && (key.isNotBlank() || provider == VoiceProvider.CUSTOM)

    override fun toString(): String = "VoiceAccount(${provider.id})"
}

/** The key and the recording travel to this address, so plain http stays inside the home network. */
object VoiceUrl {
    fun isAllowed(raw: String): Boolean {
        val uri = runCatching { java.net.URI(raw.trim()) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (uri.userInfo != null || uri.query != null || uri.fragment != null) return false
        return when (uri.scheme?.lowercase()) {
            "https" -> true
            "http" -> isLocal(host)
            else -> false
        }
    }

    private fun isLocal(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".local")) return true
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 127 || parts[0] == 10 ||
            (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 172 && parts[1] in 16..31)
    }
}

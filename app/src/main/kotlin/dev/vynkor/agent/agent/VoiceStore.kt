package dev.vynkor.agent.agent

import android.content.Context
import org.json.JSONObject

/**
 * Where dictation and read-aloud run: on the phone (the default) or at a
 * provider. Keys are sealed with the Keystore key of [ProfileCrypto] and never
 * reach the backup file or the diagnostics report.
 */
object VoiceStore {
    private const val PREFS = "vynkor_voice"
    private const val KEY_STT = "stt_provider"
    private const val KEY_TTS = "tts_provider"
    private const val KEY_PHONE_VOICE = "phone_voice"
    private const val KEY_ACCOUNT = "account_"

    /** Null = recognize on the phone. */
    fun sttProvider(context: Context): VoiceProvider? =
        VoiceProvider.byId(prefs(context).getString(KEY_STT, null))

    /** Null = the phone's own voice. */
    fun ttsProvider(context: Context): VoiceProvider? =
        VoiceProvider.byId(prefs(context).getString(KEY_TTS, null))

    fun setSttProvider(context: Context, provider: VoiceProvider?) {
        prefs(context).edit().putString(KEY_STT, provider?.id).apply()
    }

    fun setTtsProvider(context: Context, provider: VoiceProvider?) {
        prefs(context).edit().putString(KEY_TTS, provider?.id).apply()
    }

    /** One of the voices that run on the phone; null = the voice of Android. A provider goes before both. */
    internal fun phoneVoice(context: Context): PhoneVoice? =
        PhoneVoice.byId(prefs(context).getString(KEY_PHONE_VOICE, null))?.takeIf { PhoneVoices.supported }

    internal fun setPhoneVoice(context: Context, voice: PhoneVoice?) {
        prefs(context).edit().putString(KEY_PHONE_VOICE, voice?.id).apply()
    }

    /** The chosen account, or null when the phone does the job (or the setup is incomplete). */
    fun sttAccount(context: Context): VoiceAccount? =
        sttProvider(context)?.let { account(context, it) }?.takeIf { it.canRecognize }

    fun ttsAccount(context: Context): VoiceAccount? =
        ttsProvider(context)?.let { account(context, it) }?.takeIf { it.canSpeak }

    fun account(context: Context, provider: VoiceProvider): VoiceAccount {
        val sealed = prefs(context).getString(KEY_ACCOUNT + provider.id, null)
        val json = sealed?.let { ProfileCrypto.decrypt(it) } ?: return VoiceAccount(provider)
        return runCatching { fromJson(provider, json) }.getOrDefault(VoiceAccount(provider))
    }

    /** False when the Keystore refused: a key is never written in the clear. */
    fun save(context: Context, account: VoiceAccount): Boolean {
        val sealed = ProfileCrypto.encrypt(toJson(account)) ?: return false
        prefs(context).edit().putString(KEY_ACCOUNT + account.provider.id, sealed).apply()
        return true
    }

    /** Drops the key; whatever used this provider goes back to the phone. */
    fun forget(context: Context, provider: VoiceProvider) {
        val edit = prefs(context).edit().remove(KEY_ACCOUNT + provider.id)
        if (sttProvider(context) == provider) edit.remove(KEY_STT)
        if (ttsProvider(context) == provider) edit.remove(KEY_TTS)
        edit.apply()
    }

    internal fun toJson(account: VoiceAccount): String = JSONObject()
        .put("key", account.key)
        .put("base_url", account.baseUrl)
        .put("stt_model", account.sttModel)
        .put("tts_model", account.ttsModel)
        .put("voice", account.voice)
        .toString()

    internal fun fromJson(provider: VoiceProvider, text: String): VoiceAccount {
        val json = JSONObject(text)
        return VoiceAccount(
            provider = provider,
            key = json.optString("key"),
            // only the custom server has an address of its own
            baseUrl = if (provider == VoiceProvider.CUSTOM) json.optString("base_url") else provider.baseUrl,
            sttModel = json.optString("stt_model", provider.sttModel),
            ttsModel = json.optString("tts_model", provider.ttsModel),
            voice = json.optString("voice", provider.voice),
        )
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

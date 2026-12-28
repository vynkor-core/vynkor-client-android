package dev.vynkor.agent

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.vynkor.agent.agent.PhoneSpeaker
import dev.vynkor.agent.agent.PhoneVoices
import dev.vynkor.agent.agent.ProviderSpeaker
import dev.vynkor.agent.agent.Speakable
import dev.vynkor.agent.agent.TtsEngine
import dev.vynkor.agent.agent.VoiceStore

/** Reads text aloud with the voice chosen in Settings: a provider's, one of ours on the phone, or Android's. */
internal class SpeechPlayer(
    private val activity: AppCompatActivity,
    /** Read to the end. */
    private val onFinished: () -> Unit,
    /** Gave up halfway; the user has already been told why. */
    private val onFailed: () -> Unit,
) {
    private var tts: TtsEngine? = null
    private var provider: ProviderSpeaker? = null
    private var phone: PhoneSpeaker? = null
    private var speaking = false

    @Volatile
    private var ttsFailed = false

    /**
     * TTS is created on first actual use, not at activity creation: devices
     * without a speech engine then only surface the failure when the user
     * really asks to listen — not with a toast on every app entry.
     */
    private fun ttsEngine(): TtsEngine? {
        tts?.let { return it }
        if (ttsFailed) return null
        val engine = TtsEngine(activity)
        engine.onDone = {
            activity.runOnUiThread { if (!activity.isDestroyed && speaking) finish() }
        }
        engine.onInitFailed = {
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                ttsFailed = true
                tts?.shutdown()
                tts = null
                fail(activity.getString(R.string.tts_unavailable))
            }
        }
        tts = engine
        return engine
    }

    /** False when there is nothing to read or nothing to read it with. */
    fun speak(markdown: String): Boolean {
        stop()
        val text = Speakable.of(markdown)
        if (text.isBlank()) {
            activity.snack(R.string.tts_nothing_to_read)
            return false
        }
        val account = VoiceStore.ttsAccount(activity)
        // a provider without a Russian voice would read it as noise
        if (account != null && (account.provider.speaksRussian || !Speakable.isCyrillic(text))) {
            speaking = true
            provider = ProviderSpeaker(
                context = activity,
                scope = activity.lifecycleScope,
                account = account,
                onDone = { finish() },
                onError = { fail(activity.voiceErrorText(account.provider, it)) },
            ).also { it.speak(text) }
            return true
        }
        val voice = VoiceStore.phoneVoice(activity)?.takeIf { PhoneVoices.installed(activity, it) }
        // a language it does not know is left to Android
        val lang = voice?.langOf(text, activity.resources.configuration.locales[0].language)
        if (voice != null && lang != null) {
            speaking = true
            phone = PhoneSpeaker(activity, activity.lifecycleScope, voice, onDone = { finish() }).also { it.speak(text, lang) }
            return true
        }
        val engine = ttsEngine()
        if (engine == null || !engine.isUsable()) {
            activity.snack(R.string.tts_unavailable)
            return false
        }
        speaking = true
        engine.speak(text)
        return true
    }

    private fun finish() {
        speaking = false
        provider = null
        phone = null
        onFinished()
    }

    private fun fail(message: String) {
        val wasSpeaking = speaking
        stop()
        activity.snack(message)
        if (wasSpeaking) onFailed()
    }

    fun stop() {
        speaking = false
        provider?.stop()
        provider = null
        phone?.stop()
        phone = null
        tts?.stop()
    }

    fun shutdown() {
        stop()
        tts?.shutdown()
        tts = null
    }
}

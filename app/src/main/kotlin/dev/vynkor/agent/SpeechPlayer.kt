package dev.vynkor.agent

import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.vynkor.agent.agent.PhoneSpeaker
import dev.vynkor.agent.agent.PhoneVoice
import dev.vynkor.agent.agent.PhoneVoiceEngine
import dev.vynkor.agent.agent.PhoneVoices
import dev.vynkor.agent.agent.ProviderSpeaker
import dev.vynkor.agent.agent.Speakable
import dev.vynkor.agent.agent.SpeechFeed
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

    /** Set while an answer is being written; [followed] once its reading began. */
    private var feed: SpeechFeed? = null
    private var followed = false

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

    /** The voice on the phone, when it is the one that will read. */
    private fun phoneVoice() =
        if (VoiceStore.ttsAccount(activity) != null) null
        else VoiceStore.phoneVoice(activity)?.takeIf { PhoneVoices.installed(activity, it) }

    /** Something will soon be read: the voice loads meanwhile. */
    fun warm() {
        phoneVoice()?.let { PhoneVoiceEngine.warm(activity, it) }
    }

    /** An answer is about to be written; [follow] may read it on the way. */
    fun expect() {
        stop()
        val voice = phoneVoice() ?: return
        PhoneVoiceEngine.warm(activity, voice)
        feed = SpeechFeed()
    }

    /** [markdown] is the answer so far: its finished sentences are read already. */
    fun follow(markdown: String) {
        val text = Speakable.of(feed?.next(markdown) ?: return)
        if (text.none { it.isLetterOrDigit() }) return
        val reading = phone ?: run {
            // it began and broke off: the answer is on the screen
            if (followed) return
            val voice = phoneVoice()
            val lang = voice?.let { langOf(it, text) }
            if (voice == null || lang == null) {
                feed = null
                return
            }
            speaking = true
            followed = true
            PhoneSpeaker(activity, activity.lifecycleScope, voice, onDone = { finish() }).also {
                phone = it
                it.start(lang)
            }
        }
        reading.add(text)
    }

    /** The whole answer is here: reads what [follow] has not. False as in [speak]. */
    fun complete(markdown: String): Boolean {
        val rest = feed?.takeIf { followed }?.rest(markdown) ?: return speak(markdown)
        feed = null
        val reading = phone ?: return false
        Speakable.of(rest).takeIf { text -> text.any { it.isLetterOrDigit() } }?.let(reading::add)
        reading.end()
        return true
    }

    private fun langOf(voice: PhoneVoice, text: String) =
        voice.langOf(text, activity.resources.configuration.locales[0].language)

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
        val lang = voice?.let { langOf(it, text) }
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
        feed = null
        followed = false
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

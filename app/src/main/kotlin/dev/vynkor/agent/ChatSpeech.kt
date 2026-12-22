package dev.vynkor.agent

import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.vynkor.agent.agent.ChatMessage
import dev.vynkor.agent.agent.ProviderSpeaker
import dev.vynkor.agent.agent.Speakable
import dev.vynkor.agent.agent.TtsEngine
import dev.vynkor.agent.agent.VoiceStore

/** Reads chat messages aloud; [onFinished] fires when one was read to the end. */
internal class ChatSpeech(
    private val activity: AppCompatActivity,
    private val pill: View,
    private val adapter: ChatAdapter,
    private val onFinished: () -> Unit,
) {

    private var tts: TtsEngine? = null
    private var provider: ProviderSpeaker? = null
    private var speaking: ChatMessage? = null

    @Volatile
    private var ttsFailed = false

    /**
     * TTS is created on first actual use, not at activity creation: devices
     * without a speech engine then only surface the failure when the user
     * really asks to listen — not with a toast on every app entry.
     */
    private fun ttsEngine(): TtsEngine? {
        tts?.let { return it }
        if (ttsFailed) {
            activity.snack(R.string.tts_unavailable)
            return null
        }
        val engine = TtsEngine(activity)
        engine.onDone = {
            activity.runOnUiThread { if (!activity.isDestroyed && speaking != null) finish() }
        }
        engine.onInitFailed = {
            activity.runOnUiThread {
                if (activity.isDestroyed) return@runOnUiThread
                ttsFailed = true
                stop()
                tts?.shutdown()
                tts = null
                activity.snack(R.string.tts_unavailable)
            }
        }
        tts = engine
        return engine
    }

    /** Same message: stop. Another one: switch to it. */
    fun toggle(message: ChatMessage) {
        val same = speaking?.id == message.id
        stop()
        if (same) return
        val text = Speakable.of(message.content)
        if (text.isBlank()) {
            activity.snack(R.string.tts_nothing_to_read)
            return
        }
        val account = VoiceStore.ttsAccount(activity)
        // a provider without a Russian voice would read it as noise
        if (account != null && (account.provider.speaksRussian || !Speakable.isCyrillic(text))) {
            provider = ProviderSpeaker(
                context = activity,
                scope = activity.lifecycleScope,
                account = account,
                onDone = { finish() },
                onError = {
                    stop()
                    activity.snack(activity.voiceErrorText(account.provider, it))
                },
            ).also { it.speak(text) }
        } else {
            val engine = ttsEngine() ?: return
            if (!engine.isUsable()) {
                activity.snack(R.string.tts_unavailable)
                return
            }
            engine.speak(text)
        }
        speaking = message
        pill.visibility = View.VISIBLE
        adapter.setSpeaking(message)
    }

    private fun finish() {
        clear()
        onFinished()
    }

    fun stop() {
        provider?.stop()
        tts?.stop()
        clear()
    }

    private fun clear() {
        provider = null
        speaking = null
        pill.visibility = View.GONE
        adapter.setSpeaking(null)
    }

    fun shutdown() {
        provider?.stop()
        provider = null
        tts?.shutdown()
        tts = null
    }
}

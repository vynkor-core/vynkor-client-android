package dev.vynkor.agent

import androidx.appcompat.app.AppCompatActivity
import dev.vynkor.agent.agent.SttEngine
import dev.vynkor.agent.agent.VoiceStore

/**
 * The speech source is picked per recording: the setting may change while the
 * screen stays open. [onChunk] sees the audio on the recorder thread.
 */
internal fun AppCompatActivity.dictationSource(onChunk: (FloatArray) -> Unit = {}): DictationSource {
    val activity = this
    val device = LocalDictationSource(SttEngine.get(this), onChunk)
    return object : DictationSource {
        private var active: DictationSource = device

        override suspend fun prepare(): Boolean {
            val account = VoiceStore.sttAccount(activity)
            if (account == null && !activity.ensureSpeechModel()) throw DictationDeclined()
            active = if (account == null) device else ProviderDictationSource(
                account,
                SttEngine.get(activity),
                onChunk,
            ) { error, rescued ->
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    val text = voiceErrorText(account.provider, error)
                    snack(if (rescued) getString(R.string.voice_rescued_fmt, text) else text)
                }
            }
            return active.prepare()
        }

        override fun open(onFailure: () -> Unit) = active.open(onFailure)
    }
}

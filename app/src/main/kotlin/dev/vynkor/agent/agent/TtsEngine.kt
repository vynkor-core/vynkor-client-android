package dev.vynkor.agent.agent

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID

class TtsEngine(context: Context) : TextToSpeech.OnInitListener {
    // Must precede `tts`: TextToSpeech can invoke onInit synchronously inside
    // its constructor (observed on devices with a failing/absent TTS
    // engine), and onInit touches this handler.
    private val main = Handler(Looper.getMainLooper())
    private var ready = false
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext, this)

    /** Invoked on the main thread when playback finishes (or errors out). */
    var onDone: (() -> Unit)? = null

    /** Invoked on the main thread when the engine failed to initialize. */
    var onInitFailed: (() -> Unit)? = null

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finished(utteranceId)
            override fun onError(utteranceId: String?) = finished(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId)
        })
    }

    /** Text asked for before init finished; spoken from [onInit]. */
    @Volatile
    private var pending: String? = null

    @Volatile
    private var failed = false

    /** Playback is over when this one is; earlier pieces only hand over. */
    @Volatile
    private var lastUtterance: String? = null

    fun isReady(): Boolean = ready

    /** False once initialization definitively failed. */
    fun isUsable(): Boolean = !failed

    /**
     * Speaks now, or right after initialization — the engine binds
     * asynchronously, and the first tap used to be rejected as "unavailable".
     */
    fun speak(text: String) {
        if (text.isBlank() || failed) return
        if (!ready) {
            pending = text
            return
        }
        // the engine refuses anything over its limit outright, so queue pieces
        val parts = VoiceSplit.text(text, TextToSpeech.getMaxSpeechInputLength() - 1)
        val ids = parts.map { UUID.randomUUID().toString() }
        lastUtterance = ids.lastOrNull()
        parts.forEachIndexed { i, part ->
            tts.speak(part, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, ids[i])
        }
    }

    fun isSpeaking(): Boolean = pending != null || tts.isSpeaking

    fun stop() {
        pending = null
        tts.stop()
    }

    fun shutdown() {
        onDone = null
        ready = false
        tts.shutdown()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.ERROR) {
            failed = true
            pending = null
            main.post { onInitFailed?.invoke() }
            return
        }
        ready = true
        tts.language = Locale.getDefault()
        pending?.let {
            pending = null
            speak(it)
        }
    }

    private fun finished(utteranceId: String?) {
        if (utteranceId == lastUtterance) fireDone()
    }

    private fun fireDone() {
        val cb = onDone ?: return
        main.post { cb() }
    }
}

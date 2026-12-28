package dev.vynkor.agent.agent

import android.content.Context
import android.util.Log
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Process-wide, lazy on-device speech-to-text (tinyasr, speech/README.md).
 *
 * It recognizes while the user talks: audio lands in an [SttSession] on the
 * recorder thread ([feed]), [partial] hands what has gathered to the
 * recognizer and returns the text so far, [finish] returns the final text.
 *
 * Loading takes a moment, so [ensureLoaded] does it on its own thread, where
 * the callback is called too, after success and failure alike: check
 * [isReady] and hop to the main thread for UI work. [partial] and [finish]
 * are blocking and CPU-bound: call them on `Dispatchers.IO`.
 */
class SttEngine private constructor(context: Context) {

    private val app = context.applicationContext
    private val loader: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "stt-model-loader")
    }
    private val lock = Any()
    private var model: LoadedSpeechModel? = null
    private var modelId: String? = null

    /** The model of the chosen language is loaded. */
    fun isReady(): Boolean {
        val wanted = SpeechModel.pack(app)?.id
        return synchronized(lock) { model != null && modelId == wanted }
    }

    /** Loads the model of the chosen language if needed; [onReady] is called on the loader thread. */
    fun ensureLoaded(onReady: (() -> Unit)? = null) = loader.execute {
        if (!isReady()) load()
        try {
            onReady?.invoke()
        } catch (e: Exception) {
            Log.w(TAG, "ensureLoaded callback failed", e)
        }
    }

    /** Lets go of the model before its files are deleted; a recording in flight keeps it until its end. */
    fun unload() {
        synchronized(lock) {
            model?.release()
            model = null
            modelId = null
        }
    }

    /** Opens a new dictation session. Null when the model is not loaded. */
    fun newSession(): SttSession? {
        val lang = SpeechModel.lang(app)
        return synchronized(lock) { model?.takeIf { it.retain() }?.let { SttSession(it, lang) } }
    }

    /** Appends a chunk of 16 kHz mono samples in [-1, 1]. Cheap, any thread. */
    fun feed(session: SttSession, chunk: FloatArray) = session.feed(chunk)

    fun partial(session: SttSession): String = session.recognize(last = false)

    /** The final transcript; the session is over and its memory freed. */
    fun finish(session: SttSession): String = session.recognize(last = true)

    private fun load() {
        unload()
        val pack = SpeechModel.pack(app) ?: return
        try {
            check(SpeechModel.installed(app)) { "speech model is not downloaded" }
            val loaded = LoadedSpeechModel(
                SpeechModel.file(app, pack).path, SpeechModel.vadFile(app).path, NUM_THREADS,
            )
            synchronized(lock) {
                model = loaded
                modelId = pack.id
            }
            Log.i(TAG, "speech model ${pack.id} loaded")
        } catch (e: Exception) {
            Log.e(TAG, "failed to load the speech model", e)
        } catch (e: LinkageError) {
            Log.e(TAG, "no speech library for this processor", e)
        }
    }

    companion object {
        private const val TAG = "SttEngine"

        /** More would reach the slow cores, and every step waits for the slowest one. */
        private const val NUM_THREADS = 2

        @Volatile
        private var instance: SttEngine? = null

        fun get(context: Context): SttEngine =
            instance ?: synchronized(this) {
                instance ?: SttEngine(context.applicationContext).also { instance = it }
            }
    }
}

/** One recording: fed from the recorder thread, recognized on an IO thread. */
class SttSession internal constructor(private val model: LoadedSpeechModel, private val lang: String) {
    private val waiting = ArrayList<FloatArray>()
    private val transcript = SpeechTranscript()
    private var native: Pointer? = null
    private var heard = false
    private var over = false

    internal fun feed(chunk: FloatArray) {
        if (chunk.isNotEmpty()) synchronized(waiting) { waiting += chunk }
    }

    @Synchronized
    internal fun recognize(last: Boolean): String {
        if (over) return transcript.toString()
        val chunks = synchronized(waiting) { waiting.toList().also { waiting.clear() } }
        try {
            val lib = SpeechLibrary.INSTANCE
            for (chunk in chunks) {
                // some phones record digital silence first; words would be read into it
                heard = heard || hasSignalAbovePcmFloor(chunk)
                if (!heard) continue
                val session = native ?: model.newSession(lang).also { native = it }
                lib.tinyasr_session_push(session, chunk, NativeLong(chunk.size.toLong()))?.let(::read)
            }
            if (last) native?.let { lib.tinyasr_session_finish(it)?.let(::read) }
        } catch (e: Exception) {
            Log.e("SttSession", "recognition failed", e)
        }
        if (last) close()
        return transcript.toString()
    }

    private fun read(events: Pointer) = transcript.apply(events.getString(0, "UTF-8"))

    @Synchronized
    private fun close() {
        if (over) return
        over = true
        native?.let(SpeechLibrary.INSTANCE::tinyasr_session_free)
        native = null
        model.release()
    }

    /** A cancelled dictation is dropped without [SttEngine.finish]. */
    @Suppress("unused")
    protected fun finalize() = close()
}

// Near-digital silence from some capture devices can produce repeated words in the recognizer.
// Use a conservative peak floor just above 16 signed 16-bit PCM steps, about -66 dBFS.
internal fun hasSignalAbovePcmFloor(samples: FloatArray): Boolean =
    samples.any { abs(it) > 16f / 32768f }

package dev.vynkor.agent.agent

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.util.concurrent.atomic.AtomicInteger

/** `libvynkor_speech.so`, see speech/README.md. NativeLong is `size_t` on every Android ABI. */
internal interface SpeechLibrary : Library {
    fun tinyasr_load_file(asr: String, vad: String, err: ByteArray, errLen: NativeLong): Pointer?
    fun tinyasr_set_threads(models: Pointer, threads: Int)
    fun tinyasr_free(models: Pointer)
    fun vynkor_session_new(models: Pointer, lang: String, lowCpu: Int, err: ByteArray, errLen: NativeLong): Pointer?
    fun tinyasr_session_push(session: Pointer, pcm: FloatArray, n: NativeLong): Pointer?
    fun tinyasr_session_finish(session: Pointer): Pointer?
    fun tinyasr_session_free(session: Pointer)

    companion object {
        val INSTANCE: SpeechLibrary by lazy { Native.load("vynkor_speech", SpeechLibrary::class.java) }
        const val ERROR_BYTES = 512
    }
}

/**
 * A loaded model. Sessions read its memory, so it is freed with the last of
 * them: whoever holds it calls [retain] first and [release] after.
 */
internal class LoadedSpeechModel(asrPath: String, vadPath: String, threads: Int) {
    private val lib = SpeechLibrary.INSTANCE
    private val holders = AtomicInteger(1)
    private val models: Pointer

    init {
        val err = ByteArray(SpeechLibrary.ERROR_BYTES)
        models = lib.tinyasr_load_file(asrPath, vadPath, err, NativeLong(err.size.toLong()))
            ?: error("cannot load the speech model: ${Native.toString(err)}")
        lib.tinyasr_set_threads(models, threads)
    }

    /** False when the model has been freed already. */
    fun retain(): Boolean {
        while (true) {
            val now = holders.get()
            if (now == 0) return false
            if (holders.compareAndSet(now, now + 1)) return true
        }
    }

    fun release() {
        if (holders.decrementAndGet() == 0) lib.tinyasr_free(models)
    }

    fun newSession(lang: String): Pointer {
        val err = ByteArray(SpeechLibrary.ERROR_BYTES)
        return lib.vynkor_session_new(models, lang, 1, err, NativeLong(err.size.toLong()))
            ?: error("cannot start recognition: ${Native.toString(err)}")
    }
}

package dev.vynkor.agent.agent

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The loaded voice model, about 400 MB in memory, so it leaves soon after the last word. */
internal object PhoneVoiceEngine {
    private const val IDLE_MS = 60_000L

    /** As good as more steps to the ear, and still several times faster than speech. */
    private const val STEPS = 8

    // the model is used from this thread only
    private val lane = Executors.newSingleThreadExecutor { Thread(it, "voice") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + lane)
    private var tts: OfflineTts? = null
    private var loaded: String? = null
    private var leaving: Job? = null

    suspend fun say(context: Context, voice: PhoneVoice, text: String, lang: String): GeneratedAudio = withContext(lane) {
        leaving?.cancel()
        try {
            val dir = PhoneVoices.dir(context, voice).path
            val engine = tts?.takeIf { loaded == dir } ?: run {
                release()
                loadLibrary(context)
                OfflineTts(null, config(voice, dir)).also {
                    tts = it
                    loaded = dir
                }
            }
            engine.generateWithConfig(text, GenerationConfig(sid = voice.speaker, numSteps = STEPS, extra = mapOf("lang" to lang)))
        } finally {
            leaving = scope.launch {
                delay(IDLE_MS)
                release()
            }
        }
    }

    private var ready = false

    /** Loads the downloaded library, in the order its parts need each other, if it is exactly ours. */
    private fun loadLibrary(context: Context) {
        if (ready) return
        val dir = PhoneVoices.engineDir(context)
        val libs = PhoneVoices.engine(context).libs
        val files = LIBS.map { File(dir, it) }
        for (file in files) {
            if (Downloader.sha256(file) != libs[file.name]) {
                dir.deleteRecursively()
                throw IOException("the voice engine is damaged")
            }
        }
        try {
            @Suppress("UnsafeDynamicallyLoadedCode")
            for (file in files) System.load(file.path)
        } catch (e: UnsatisfiedLinkError) {
            throw IOException("the voice engine does not start", e)
        }
        ready = true
    }

    private val LIBS = listOf("libonnxruntime.so", "libsherpa-onnx-jni.so")

    fun unload(then: () -> Unit = {}) {
        scope.launch {
            release()
            then()
        }
    }

    private fun release() {
        tts?.release()
        tts = null
        loaded = null
    }

    private fun config(voice: PhoneVoice, dir: String): OfflineTtsConfig {
        // two threads are the fastest on big.LITTLE phones: more would wait for the slow cores
        val model = if (voice.pack == PhoneVoices.PIPER) {
            OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = "$dir/model.onnx", tokens = "$dir/tokens.txt", dataDir = "$dir/espeak-ng-data",
                ),
                numThreads = 2,
            )
        } else {
            OfflineTtsModelConfig(
                supertonic = OfflineTtsSupertonicModelConfig(
                    durationPredictor = "$dir/duration_predictor.int8.onnx",
                    textEncoder = "$dir/text_encoder.int8.onnx",
                    vectorEstimator = "$dir/vector_estimator.int8.onnx",
                    vocoder = "$dir/vocoder.int8.onnx",
                    ttsJson = "$dir/tts.json",
                    unicodeIndexer = "$dir/unicode_indexer.bin",
                    voiceStyle = "$dir/voice.bin",
                ),
                numThreads = 2,
            )
        }
        return OfflineTtsConfig(model = model)
    }
}

/** Reads text with a voice on the phone: the next piece is made while the current one sounds. */
internal class PhoneSpeaker(
    context: Context,
    private val scope: CoroutineScope,
    private val voice: PhoneVoice,
    private val onDone: () -> Unit,
) {
    private val app = context.applicationContext
    private var job: Job? = null

    fun speak(text: String, lang: String) {
        stop()
        job = scope.launch {
            try {
                readAll(pieces(text), lang)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // no sound output, a damaged model: the answer is still on the screen
                Log.w("PhoneSpeaker", "cannot read aloud", e)
            }
            onDone()
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun readAll(pieces: List<String>, lang: String) = coroutineScope {
        val ready = Channel<GeneratedAudio>(1)
        launch {
            for (piece in pieces) ready.send(PhoneVoiceEngine.say(app, voice, piece, lang))
            ready.close()
        }
        withContext(Dispatchers.IO) {
            var track: AudioTrack? = null
            var frames = 0
            try {
                for (audio in ready) {
                    val out = track ?: open(audio.sampleRate).also { track = it }
                    frames += write(out, audio.samples)
                    frames += write(out, FloatArray(audio.sampleRate / 8))
                }
                track?.let { finish(it, frames) }
            } finally {
                track?.run {
                    pause()
                    flush()
                    release()
                }
            }
        }
    }

    private fun open(rate: Int): AudioTrack {
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val least = AudioTrack.getMinBufferSize(rate, format.channelMask, format.encoding)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(format)
            // a quarter of a second, in whole frames of four bytes
            .setBufferSizeInBytes(maxOf(least, rate / 4 * 4))
            .build()
            .also { it.play() }
    }

    private suspend fun write(track: AudioTrack, samples: FloatArray): Int {
        val step = track.sampleRate / 10
        var at = 0
        while (at < samples.size) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val written = track.write(samples, at, minOf(step, samples.size - at), AudioTrack.WRITE_BLOCKING)
            // the output went away, for example with the media server
            if (written <= 0) break
            at += written
        }
        return at
    }

    /** Waits for the last word. A track starts to play only when its buffer is full, hence the silence. */
    private suspend fun finish(track: AudioTrack, frames: Int) {
        write(track, FloatArray(track.bufferSizeInFrames))
        var left = track.bufferSizeInFrames * 1000L / track.sampleRate + 300
        while (track.playbackHeadPosition < frames && left > 0) {
            delay(20)
            left -= 20
        }
    }

    companion object {
        /**
         * The first piece is short, so the voice starts soon. Each next one may be longer, as it is made
         * while the one before sounds; long pieces sound smoother.
         */
        fun pieces(text: String): List<String> {
            val lines = text.lines().map { it.trim() }.filter { line -> line.any { it.isLetterOrDigit() } }
                // a line of a list has no full stop, and without one the voice runs on into the next
                .joinToString(" ") { if (it.last().isLetterOrDigit() || it.last() == ')') "$it." else it }
            val pieces = ArrayList<String>()
            var rest = lines
            for (size in FIRST) {
                val piece = VoiceSplit.text(rest, size).firstOrNull() ?: return pieces
                pieces += piece
                rest = rest.substring(rest.indexOf(piece) + piece.length).trim()
            }
            return pieces + VoiceSplit.text(rest, NEXT)
        }

        private val FIRST = listOf(70, 120)
        private const val NEXT = 200
    }
}

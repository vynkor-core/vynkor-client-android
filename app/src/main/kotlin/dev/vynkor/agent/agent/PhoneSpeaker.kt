package dev.vynkor.agent.agent

import android.app.ActivityManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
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

private const val TAG = "PhoneSpeaker"

/** The loaded voice model, 200 to 300 MB in memory, so it leaves soon after the last word. */
internal object PhoneVoiceEngine {
    private const val IDLE_MS = 60_000L

    /** Loaded ahead, it also waits for the question and the answer. */
    private const val WARM_MS = 180_000L

    /** As good as more steps to the ear, and still several times faster than speech. */
    const val STEPS = 8

    /** For the first words: a third faster, and in a short phrase hard to tell from [STEPS]. */
    const val FAST_STEPS = 5

    // the model is used from this thread only
    private val lane = Executors.newSingleThreadExecutor { Thread(it, "voice") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + lane)
    private var tts: OfflineTts? = null
    private var loaded: String? = null
    private var leaving: Job? = null

    suspend fun say(context: Context, voice: PhoneVoice, text: String, lang: String, steps: Int): GeneratedAudio = withContext(lane) {
        leaving?.cancel()
        try {
            generate(engine(context, voice), voice, text, lang, steps)
        } finally {
            leaveIn(IDLE_MS)
        }
    }

    /** Loads the model before there is anything to say. A phone short of memory waits for the words. */
    fun warm(context: Context, voice: PhoneVoice) {
        val app = context.applicationContext
        val manager = app.getSystemService(ActivityManager::class.java)
        if (manager.isLowRamDevice || ActivityManager.MemoryInfo().also(manager::getMemoryInfo).lowMemory) return
        scope.launch {
            leaving?.cancel()
            try {
                val cold = loaded != PhoneVoices.dir(app, voice).path
                val engine = engine(app, voice)
                // the first words take longer than any later ones, so let them be these
                if (cold) generate(engine, voice, "Да.", "ru", FAST_STEPS)
            } catch (e: Exception) {
                // say() will meet the same and report it
                Log.w(TAG, "cannot load the voice", e)
            } finally {
                leaveIn(WARM_MS)
            }
        }
    }

    private fun engine(context: Context, voice: PhoneVoice): OfflineTts {
        val dir = PhoneVoices.dir(context, voice).path
        return tts?.takeIf { loaded == dir } ?: run {
            release()
            val start = SystemClock.elapsedRealtime()
            loadLibrary(context)
            OfflineTts(null, config(voice, dir)).also {
                tts = it
                loaded = dir
                Log.i(TAG, "voice loaded in ${SystemClock.elapsedRealtime() - start} ms")
            }
        }
    }

    private fun generate(engine: OfflineTts, voice: PhoneVoice, text: String, lang: String, steps: Int): GeneratedAudio {
        val start = SystemClock.elapsedRealtime()
        val config = GenerationConfig(sid = voice.speaker, numSteps = steps, extra = mapOf("lang" to lang))
        return engine.generateWithConfig(text, config).also {
            val sound = it.samples.size * 1000L / it.sampleRate
            Log.i(TAG, "${text.length} letters, $sound ms of sound made in ${SystemClock.elapsedRealtime() - start} ms")
        }
    }

    private fun leaveIn(ms: Long) {
        leaving?.cancel()
        leaving = scope.launch {
            delay(ms)
            release()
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

    private var texts = Channel<String>(Channel.UNLIMITED)

    fun speak(text: String, lang: String) {
        start(lang)
        add(text)
        end()
    }

    /** Reads what [add] brings, until [end]. */
    fun start(lang: String) {
        stop()
        val texts = Channel<String>(Channel.UNLIMITED).also { texts = it }
        job = scope.launch {
            try {
                readAll(texts, lang)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // no sound output, a damaged model: the answer is still on the screen
                Log.w(TAG, "cannot read aloud", e)
            }
            onDone()
        }
    }

    fun add(text: String) {
        texts.trySend(text)
    }

    fun end() {
        texts.close()
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun readAll(texts: Channel<String>, lang: String) = coroutineScope {
        val ready = Channel<GeneratedAudio>(1)
        launch {
            var made = 0
            for (text in texts) {
                for (piece in pieces(text, made)) {
                    val steps = if (made++ < 2) PhoneVoiceEngine.FAST_STEPS else PhoneVoiceEngine.STEPS
                    ready.send(PhoneVoiceEngine.say(app, voice, piece, lang, steps))
                }
            }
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
            .also {
                it.play()
                Log.i(TAG, "sound")
            }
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
         * while the one before sounds; long pieces sound smoother. [made] pieces have gone before.
         */
        fun pieces(text: String, made: Int = 0): List<String> {
            val lines = text.lines().map { it.trim() }.filter { line -> line.any { it.isLetterOrDigit() } }
                // a line of a list has no full stop, and without one the voice runs on into the next
                .joinToString(" ") { if (it.last().isLetterOrDigit() || it.last() == ')') "$it." else it }
            val pieces = ArrayList<String>()
            var rest = lines
            if (made == 0) opening(rest)?.let {
                pieces += it
                rest = rest.substring(it.length).trim()
            }
            for (size in FIRST.drop(maxOf(made - 1, 0))) {
                val piece = VoiceSplit.text(rest, size).firstOrNull() ?: return pieces
                pieces += piece
                rest = rest.substring(rest.indexOf(piece) + piece.length).trim()
            }
            return pieces + VoiceSplit.text(rest, NEXT)
        }

        /** The words up to the first pause, if there is one soon. */
        private fun opening(text: String): String? {
            if (text.length <= OPENING.last) return null
            val end = OPENING.firstOrNull { text[it - 1] in ",;:.!?…" && text[it].isWhitespace() } ?: return null
            return text.substring(0, end)
        }

        private val OPENING = 14..45
        private val FIRST = listOf(60, 100)
        private const val NEXT = 200
    }
}

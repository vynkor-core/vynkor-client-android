package dev.vynkor.agent

import dev.vynkor.agent.agent.SttEngine
import dev.vynkor.agent.agent.SttRecorder
import dev.vynkor.agent.agent.VoiceAccount
import dev.vynkor.agent.agent.VoiceClient
import dev.vynkor.agent.agent.VoiceException
import dev.vynkor.agent.agent.VoiceSplit
import dev.vynkor.agent.agent.WavFile
import dev.vynkor.agent.agent.hasSignalAbovePcmFloor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Records on the phone, recognizes at a provider once the user stops. When the
 * provider fails the recording is not lost: the on-device model reads it.
 */
internal class ProviderDictationSource(
    private val account: VoiceAccount,
    private val device: SttEngine,
    /** Every recorded chunk, on the recorder thread. */
    private val onChunk: (FloatArray) -> Unit = {},
    /** Called off the main thread; the flag tells whether the phone rescued the text. */
    private val onProviderError: (VoiceException, rescued: Boolean) -> Unit,
) : DictationSource {

    override suspend fun prepare(): Boolean = true

    override fun open(onFailure: () -> Unit): DictationRecording? {
        val samples = SampleBuffer()
        val recorder = SttRecorder()
        if (!recorder.start(
                onChunk = {
                    samples.add(it)
                    onChunk(it)
                },
                onFailure = onFailure,
            )
        ) return null
        return object : DictationRecording {
            override fun stopCapture() = recorder.stop()

            // the provider is asked once, with the whole recording
            override fun partial(): String? = null
            override fun finish(): String? = recognize(samples.toFloats())
        }
    }

    private fun recognize(samples: FloatArray): String? {
        // silence costs money and makes models invent words
        if (!hasSignalAbovePcmFloor(samples)) return ""
        return try {
            val client = VoiceClient(account)
            val pcm = ShortArray(samples.size) { (samples[it] * 32768f).toInt().coerceIn(-32768, 32767).toShort() }
            VoiceSplit.audio(pcm, SAMPLE_RATE, account.provider.maxAudioSeconds)
                .map { client.transcribe(WavFile.encode(it, SAMPLE_RATE)) }
                .filter { it.isNotBlank() }
                .joinToString(" ")
        } catch (e: VoiceException) {
            val text = onDevice(samples)
            onProviderError(e, text.isNotBlank())
            text.ifBlank { null }
        }
    }

    private fun onDevice(samples: FloatArray): String {
        val loaded = CountDownLatch(1)
        device.ensureLoaded { loaded.countDown() }
        if (!loaded.await(MODEL_LOAD_SECONDS, TimeUnit.SECONDS)) return ""
        val session = device.newSession() ?: return ""
        // window by window: one decode of a five-minute buffer would exhaust memory
        for (from in samples.indices step FEED_SAMPLES) {
            device.feed(session, samples.copyOfRange(from, minOf(from + FEED_SAMPLES, samples.size)))
            device.partial(session)
        }
        return device.finish(session)
    }

    /** Fed by the recorder thread, read after it stopped. */
    private class SampleBuffer {
        private val chunks = ArrayList<FloatArray>()

        @Synchronized
        fun add(chunk: FloatArray) {
            chunks += chunk
        }

        @Synchronized
        fun toFloats(): FloatArray {
            val out = FloatArray(chunks.sumOf { it.size })
            var at = 0
            chunks.forEach {
                it.copyInto(out, at)
                at += it.size
            }
            return out
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FEED_SAMPLES = 15 * SAMPLE_RATE
        const val MODEL_LOAD_SECONDS = 20L
    }
}

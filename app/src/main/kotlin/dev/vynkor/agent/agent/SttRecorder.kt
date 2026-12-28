package dev.vynkor.agent.agent

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log

/** Streams 16 kHz mono samples directly to one local recognition session. */
internal class SttRecorder {
    private val recordLock = Any()

    @Volatile
    private var recording = false
    private var device: AudioRecord? = null
    private var reader: Thread? = null

    @SuppressLint("MissingPermission") // the screens ask first; a refusal is caught here
    fun start(onChunk: (FloatArray) -> Unit, onFailure: () -> Unit): Boolean {
        val record = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(8192, 2 * AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                )))
                .build()
        } catch (error: Exception) {
            Log.w(TAG, "Could not open the microphone", error)
            return false
        }
        try {
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (error: Exception) {
            Log.w(TAG, "Could not start microphone capture", error)
            record.release()
            return false
        }

        synchronized(recordLock) {
            device = record
            recording = true
        }
        reader = Thread({ read(record, onChunk, onFailure) }, "stt-recorder").apply { start() }
        return true
    }

    fun stop() {
        synchronized(recordLock) {
            recording = false
            try {
                device?.stop()
            } catch (error: IllegalStateException) {
                Log.w(TAG, "Could not stop microphone capture", error)
            }
        }
        try {
            reader?.join(JOIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        reader = null
    }

    private fun read(record: AudioRecord, onChunk: (FloatArray) -> Unit, onFailure: () -> Unit) {
        val buffer = ShortArray(CHUNK_SAMPLES)
        try {
            while (recording) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    onChunk(FloatArray(read) { buffer[it] / 32768f })
                } else if (recording) {
                    error("Microphone read returned $read")
                }
            }
        } catch (error: Exception) {
            if (recording) {
                Log.w(TAG, "Microphone capture failed", error)
                onFailure()
            }
        } finally {
            synchronized(recordLock) {
                recording = false
                device = null
                record.release()
            }
        }
    }

    private companion object {
        const val TAG = "SttRecorder"
        const val SAMPLE_RATE = 16000
        const val CHUNK_SAMPLES = SAMPLE_RATE / 25
        const val JOIN_TIMEOUT_MS = 1000L
    }
}

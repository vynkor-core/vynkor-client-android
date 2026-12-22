package dev.vynkor.agent

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Loudness of the microphone for the orb, and the moment a spoken question is
 * over. The room's own noise is the reference, so a fan does not count as
 * speech. Fed from the recorder thread, [level] is read from anywhere.
 */
internal class SpeechMeter(private val sampleRate: Int = 16_000) {
    enum class Verdict { GOING, FINISHED, NOTHING_SAID }

    /** 0 = silence, 1 = loud voice. */
    @Volatile
    var level = 0f
        private set

    private var floor = START_FLOOR
    private var spokenMs = 0f
    private var quietMs = 0f

    fun add(chunk: FloatArray): Verdict {
        if (chunk.isEmpty()) return Verdict.GOING
        var sum = 0.0
        chunk.forEach { sum += it * it }
        val db = (20 * log10(sqrt(sum / chunk.size) + 1e-6)).toFloat()
        val ms = chunk.size * 1000f / sampleRate
        // falls at once, climbs slowly: pauses between words keep it down
        floor = if (db < floor) maxOf(db, LOWEST_FLOOR) else floor + FLOOR_RISE_PER_MS * ms
        val above = db - floor
        level = ((above - 4f) / 30f).coerceIn(0f, 1f)
        if (above > SPEECH_ABOVE && db > SPEECH_MIN) {
            spokenMs += ms
            quietMs = 0f
        } else {
            quietMs += ms
        }
        return when {
            spokenMs >= MIN_SPEECH_MS && quietMs >= END_QUIET_MS -> Verdict.FINISHED
            spokenMs < MIN_SPEECH_MS && quietMs >= NOTHING_MS -> Verdict.NOTHING_SAID
            else -> Verdict.GOING
        }
    }

    private companion object {
        const val START_FLOOR = -45f
        const val LOWEST_FLOOR = -65f
        const val FLOOR_RISE_PER_MS = 0.0012f
        const val SPEECH_ABOVE = 10f
        const val SPEECH_MIN = -48f
        const val MIN_SPEECH_MS = 240f
        const val END_QUIET_MS = 1_700f
        const val NOTHING_MS = 8_000f
    }
}

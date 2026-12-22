package dev.vynkor.agent

import dev.vynkor.agent.HomeVoiceButton.Mode
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/** Where the parts of the orb are right now. Every value glides to its target, so modes never jump. */
internal class OrbMotion {
    /** Turn of the cookie, degrees. */
    var angle = 0f
        private set
    var cookie = 1f
        private set
    var ring = 1f
        private set

    /** Strength of the outgoing rings, 0..1. */
    var waves = 0f
        private set
    var seconds = 0f
        private set

    private var speed = 0f

    fun kick() {
        speed = KICK_SPEED
    }

    /** Advances by [dt] seconds; false once an idle orb stands still. */
    fun step(dt: Float, mode: Mode, loudness: Float): Boolean {
        seconds += dt
        val pulse = sin(seconds * 5.2f) * 0.6f + sin(seconds * 8.7f) * 0.4f
        val turn = when (mode) {
            Mode.IDLE -> 0f
            Mode.WAITING -> 40f
            Mode.LISTENING -> 16f
            Mode.THINKING -> 85f
            Mode.SPEAKING -> 26f
        }
        val cookieTo = when (mode) {
            Mode.LISTENING -> 1f + 0.24f * loudness
            Mode.THINKING -> 0.93f + 0.03f * sin(seconds * 3f)
            Mode.SPEAKING -> 1.05f + 0.07f * pulse
            else -> 1f
        }
        val ringTo = when (mode) {
            Mode.LISTENING -> 0.96f + 0.12f * loudness
            Mode.THINKING -> 0.94f
            Mode.SPEAKING -> 0.98f + 0.03f * pulse
            else -> 1f
        }
        val wavesTo = when (mode) {
            Mode.LISTENING -> 0.35f + 0.65f * loudness
            Mode.SPEAKING -> 0.8f
            else -> 0f
        }
        speed = glide(speed, turn, dt, 3f)
        cookie = glide(cookie, cookieTo, dt, 14f)
        ring = glide(ring, ringTo, dt, 10f)
        waves = glide(waves, wavesTo, dt, 5f)
        angle = (angle + speed * dt) % 360f
        if (mode != Mode.IDLE) return true
        return speed > 0.5f || abs(cookie - 1f) > 0.002f || abs(ring - 1f) > 0.002f || waves > 0.01f
    }

    private fun glide(from: Float, to: Float, dt: Float, rate: Float) = to + (from - to) * exp(-rate * dt)

    private companion object {
        const val KICK_SPEED = 260f
    }
}

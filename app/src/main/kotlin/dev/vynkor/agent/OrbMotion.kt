package dev.vynkor.agent

import dev.vynkor.agent.HomeVoiceButton.Mode
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/**
 * Where the parts of the orb are right now. Every value glides to its target,
 * so modes never jump. The orb itself keeps its size: only what is inside moves.
 */
internal class OrbMotion {
    var seconds = 0f
        private set

    /** Turn of the cookie, degrees. */
    var angle = 0f
        private set
    var cookie = 1f
        private set

    /** How deep the scallops of the cookie are. */
    var depth = CALM_DEPTH
        private set

    /** Light around the core, 0..1. */
    var glow = 0f
        private set

    /** Strength of the outgoing rings, 0..1. */
    var waves = 0f
        private set

    /** Height of the living outline behind the cookie, 0..1. */
    var voice = 0f
        private set

    /** The comet that runs around while an answer is prepared, 0..1. */
    var comet = 0f
        private set

    /** The key turns from a rounded square into a circle, 0..1. */
    var round = 0f
        private set
    var key = 1f
        private set

    /** Size of the picture on the key; it pops in when it changes. */
    var icon = 1f
        private set

    private var speed = 0f
    private var keySpeed = 0f
    private var iconSpeed = 0f

    fun kick() {
        speed = KICK_SPEED
    }

    fun swapIcon() {
        icon = 0.3f
        iconSpeed = 0f
    }

    /** Advances by [dt] seconds; false once an idle orb only breathes. */
    fun step(dt: Float, mode: Mode, loudness: Float, pressed: Boolean = false): Boolean {
        seconds += dt
        val pulse = sin(seconds * 5.2f) * 0.6f + sin(seconds * 8.7f) * 0.4f
        val breath = sin(seconds * 1.3f)
        val turn = when (mode) {
            Mode.IDLE -> CALM_SPEED
            Mode.WAITING -> 40f
            Mode.LISTENING -> 18f
            Mode.THINKING -> 70f
            Mode.SPEAKING -> 26f
        }
        val cookieTo = when (mode) {
            Mode.IDLE -> 1f + 0.015f * breath
            Mode.LISTENING -> 1f + 0.12f * loudness
            Mode.THINKING -> 0.95f + 0.03f * sin(seconds * 3f)
            Mode.SPEAKING -> 1.03f + 0.05f * pulse
            else -> 1f
        }
        val depthTo = when (mode) {
            Mode.LISTENING -> CALM_DEPTH + 0.05f * loudness
            Mode.THINKING -> 0.085f + 0.035f * sin(seconds * 2.4f)
            Mode.SPEAKING -> CALM_DEPTH + 0.02f * pulse
            else -> CALM_DEPTH
        }
        val glowTo = when (mode) {
            Mode.IDLE -> 0.22f + 0.1f * breath
            Mode.LISTENING -> 0.4f + 0.6f * loudness
            Mode.THINKING -> 0.5f + 0.2f * sin(seconds * 3f)
            Mode.SPEAKING -> 0.6f + 0.3f * pulse
            else -> 0.4f
        }
        val wavesTo = when (mode) {
            Mode.LISTENING -> 0.35f + 0.65f * loudness
            Mode.SPEAKING -> 0.8f
            else -> 0f
        }
        val voiceTo = when (mode) {
            Mode.LISTENING -> 0.25f + 0.75f * loudness
            Mode.SPEAKING -> 0.55f + 0.3f * pulse
            else -> 0f
        }
        speed = glide(speed, turn, dt, 3f)
        cookie = glide(cookie, cookieTo, dt, 14f)
        depth = glide(depth, depthTo, dt, 9f)
        glow = glide(glow, glowTo, dt, 8f)
        waves = glide(waves, wavesTo, dt, 5f)
        voice = glide(voice, voiceTo, dt, 10f)
        comet = glide(comet, if (mode == Mode.THINKING || mode == Mode.WAITING) 1f else 0f, dt, 5f)
        round = glide(round, if (mode == Mode.IDLE) 0f else 1f, dt, 9f)
        val keyTo = if (pressed) 0.88f else 1f + if (mode == Mode.LISTENING) 0.06f * loudness else 0f
        keySpeed += ((keyTo - key) * STIFFNESS - keySpeed * DAMPING) * dt
        key += keySpeed * dt
        iconSpeed += ((1f - icon) * STIFFNESS - iconSpeed * DAMPING) * dt
        icon += iconSpeed * dt
        angle = (angle + speed * dt) % 360f
        if (mode != Mode.IDLE || pressed) return true
        return speed > CALM_SPEED + 1f || waves > 0.01f || voice > 0.01f || comet > 0.01f || round > 0.01f ||
            abs(cookie - 1f) > 0.02f || abs(key - 1f) > 0.003f || abs(icon - 1f) > 0.003f
    }

    private fun glide(from: Float, to: Float, dt: Float, rate: Float) = to + (from - to) * exp(-rate * dt)

    companion object {
        const val CALM_DEPTH = 0.0625f
        private const val CALM_SPEED = 5f
        private const val KICK_SPEED = 260f

        // a spring that overshoots once; stable for steps up to 64 ms
        private const val STIFFNESS = 260f
        private const val DAMPING = 18f
    }
}

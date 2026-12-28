package dev.vynkor.agent

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.SystemClock
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.graphics.ColorUtils
import com.google.android.material.R as MaterialR
import com.google.android.material.color.MaterialColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Berry voice orb, proportions from the desktop CookieOrb (orb.slint, 176
 * units = outer radius here): surfaceContainerLow disc, primaryContainer
 * ring, scalloped cookie (tertiaryContainer, secondaryContainer at night),
 * surface core and the rounded-square mic key. Scales with available width.
 *
 * During a conversation the same shapes move: the cookie turns, and breathes
 * with the voice it hears or reads. The orb keeps its size all along. At rest it
 * only breathes, at half the frame rate, and not at all without animations.
 */
class HomeVoiceButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatImageButton(context, attrs) {
    private val motion = OrbMotion()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cometPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outer = MaterialColors.getColor(this, MaterialR.attr.colorSurfaceContainerLow)
    private val ring = MaterialColors.getColor(this, MaterialR.attr.colorPrimaryContainer)
    private val cookie = MaterialColors.getColor(
        this,
        if (isNight()) MaterialR.attr.colorSecondaryContainer else MaterialR.attr.colorTertiaryContainer,
    )
    private val core = MaterialColors.getColor(this, MaterialR.attr.colorSurface)
    private val key = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
    private val keyIdle = MaterialColors.getColor(this, MaterialR.attr.colorSecondaryContainer)

    private val icon = MaterialColors.getColor(this, MaterialR.attr.colorOnPrimary)
    private val iconIdle = MaterialColors.getColor(this, MaterialR.attr.colorOnSecondaryContainer)

    /** Without a connected host the key steps back to a tonal one: still a button, no longer the call to act. */
    var connected: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            keyPaint.color = if (value) key else keyIdle
            imageTintList = ColorStateList.valueOf(if (value) icon else iconIdle)
            invalidate()
        }

    enum class Mode { IDLE, WAITING, LISTENING, THINKING, SPEAKING }

    var mode: Mode = Mode.IDLE
        set(value) {
            if (field == value) return
            if ((field == Mode.IDLE) != (value == Mode.IDLE) && ValueAnimator.areAnimatorsEnabled()) motion.swapIcon()
            field = value
            setImageResource(if (value == Mode.IDLE) R.drawable.ic_mic_large else R.drawable.ic_stop_large)
            invalidate()
        }

    /** Microphone loudness, 0..1; asked once per frame while listening. */
    var loudness: () -> Float = { 0f }

    private var lastFrameMs = 0L

    /** A short turn as an answer to a touch. */
    fun nudge() {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        motion.kick()
        invalidate()
    }

    private val keyRect = RectF()
    private var cookiePath = Path()
    private var cookieDepth = 0f
    private val voicePath = Path()

    init {
        keyPaint.color = key
        val shadow = ColorUtils.setAlphaComponent(key, 89)
        keyPaint.setShadowLayer(18f * resources.displayMetrics.density, 0f, 8f * resources.displayMetrics.density, shadow)
        paint.style = Paint.Style.FILL
    }

    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
        val maxSize = (300 * resources.displayMetrics.density).roundToInt()
        val size = minOf((availableWidth * 0.84f).roundToInt(), maxSize)
        val square = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        super.onMeasure(square, square)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val radius = minOf(w, h) / 2f
        cookieDepth = 0f
        if (radius > 0f) {
            glowPaint.shader = RadialGradient(
                w / 2f, h / 2f, radius * RING,
                intArrayOf(key, key, ColorUtils.setAlphaComponent(key, 0)), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP,
            )
            cometPaint.shader = SweepGradient(
                w / 2f, h / 2f,
                intArrayOf(ColorUtils.setAlphaComponent(key, 0), ColorUtils.setAlphaComponent(key, 0), key), floatArrayOf(0f, 0.45f, 0.97f),
            )
            cometPaint.strokeWidth = radius * 0.035f
        }
        val half = radius * 0.307f
        keyRect.set(w / 2f - half, h / 2f - half, w / 2f + half, h / 2f + half)
    }

    override fun onDraw(canvas: Canvas) {
        val moving = advance()
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(cx, cy)
        paint.color = outer
        canvas.drawCircle(cx, cy, radius, paint)
        if (motion.waves > 0.01f) drawWaves(canvas, cx, cy, radius)
        paint.color = ring
        canvas.drawCircle(cx, cy, radius * RING, paint)
        glowPaint.alpha = (90 * motion.glow).roundToInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, radius * RING, glowPaint)
        if (motion.voice > 0.01f) drawVoice(canvas, cx, cy, radius)
        if (motion.comet > 0.01f) drawComet(canvas, cx, cy, radius)
        if (cookieDepth != motion.depth) {
            cookieDepth = motion.depth
            cookiePath = CookieShape.path(cx, cy, radius * COOKIE, lobes = 9, depth = cookieDepth)
        }
        paint.color = cookie
        canvas.save()
        canvas.rotate(motion.angle, cx, cy)
        canvas.scale(motion.cookie, motion.cookie, cx, cy)
        canvas.drawPath(cookiePath, paint)
        canvas.restore()
        paint.color = core
        canvas.drawCircle(cx, cy, radius * 0.443f, paint)
        canvas.save()
        canvas.scale(motion.key, motion.key, cx, cy)
        val corner = keyRect.width() * (1f / 3f + motion.round / 6f)
        canvas.drawRoundRect(keyRect, corner, corner, keyPaint)
        canvas.scale(motion.icon, motion.icon, cx, cy)
        super.onDraw(canvas)
        canvas.restore()
        if (moving) postInvalidateOnAnimation()
        else if (connected && ValueAnimator.areAnimatorsEnabled()) postInvalidateDelayed(CALM_FRAME_MS)
    }

    /** A soft outline that rises and falls with the voice, inside the ring. */
    private fun drawVoice(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        for (layer in 0..1) {
            val time = motion.seconds * if (layer == 0) 2.1f else -1.6f
            val height = motion.voice * (if (layer == 0) 0.055f else 0.04f)
            voicePath.rewind()
            for (i in 0 until VOICE_STEPS) {
                val angle = 2 * PI.toFloat() * i / VOICE_STEPS
                val wave = sin(3 * angle + time) * 0.5f + sin(5 * angle - time * 1.7f) * 0.3f + sin(8 * angle + time * 2.3f) * 0.2f
                val r = radius * minOf(COOKIE + 0.06f + motion.voice * 0.07f + height * wave, RING)
                val x = cx + r * cos(angle)
                val y = cy + r * sin(angle)
                if (i == 0) voicePath.moveTo(x, y) else voicePath.lineTo(x, y)
            }
            voicePath.close()
            paint.color = ColorUtils.setAlphaComponent(key, (48 * minOf(1f, motion.voice * 2f)).roundToInt())
            canvas.drawPath(voicePath, paint)
        }
    }

    /** A light with a tail running around the inner edge of the ring. */
    private fun drawComet(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        cometPaint.alpha = (255 * motion.comet).roundToInt().coerceIn(0, 255)
        canvas.save()
        canvas.rotate(motion.seconds * 210f % 360f, cx, cy)
        val r = radius * (RING - 0.045f)
        canvas.drawArc(cx - r, cy - r, cx + r, cy + r, 160f, 188f, false, cometPaint)
        canvas.restore()
    }

    /** Two rings running from the edge of the orb outwards, fading on the way. */
    private fun drawWaves(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        for (i in 0..1) {
            val t = (motion.seconds * 0.7f + i * 0.5f) % 1f
            paint.color = ColorUtils.setAlphaComponent(ring, (150 * (1 - t) * motion.waves).roundToInt())
            canvas.drawCircle(cx, cy, radius * (RING + (1f - RING) * t), paint)
        }
    }

    /** Moves to the current moment; false when everything has come to rest. */
    private fun advance(): Boolean {
        if (!ValueAnimator.areAnimatorsEnabled()) return false
        val now = SystemClock.uptimeMillis()
        val passed = if (lastFrameMs == 0L) 16L else (now - lastFrameMs).coerceIn(1, 64)
        val moving = motion.step(passed / 1000f, mode, if (mode == Mode.LISTENING) loudness() else 0f, isPressed)
        lastFrameMs = now
        return moving
    }

    private companion object {
        const val RING = 0.852f
        const val COOKIE = 0.636f
        const val VOICE_STEPS = 120
        const val CALM_FRAME_MS = 33L
    }
}

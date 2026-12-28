package dev.vynkor.agent

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.sin

/**
 * Bars that rise and fall while something is read aloud. They move only while they are on the
 * screen, and stand still when animations are off in Android.
 */
internal class SoundBarsDrawable(context: Context) : Drawable() {
    private val size = (24 * context.resources.displayMetrics.density).toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var tint: ColorStateList? = null

    override fun draw(canvas: Canvas) {
        val moves = ValueAnimator.areAnimatorsEnabled()
        val now = if (moves) SystemClock.uptimeMillis() else 0L
        val unit = bounds.width() / 24f
        for (i in 0 until BARS) {
            val half = height(i, now) * unit / 2
            val x = bounds.left + (4.5f + i * 5f) * unit
            val y = bounds.exactCenterY()
            canvas.drawRoundRect(x - 1.25f * unit, y - half, x + 1.25f * unit, y + half, 1.25f * unit, 1.25f * unit, paint)
        }
        if (moves) invalidateSelf()
    }

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size

    override fun setTintList(tint: ColorStateList?) {
        this.tint = tint
        onStateChange(state)
    }

    override fun isStateful() = tint?.isStateful == true

    override fun onStateChange(state: IntArray): Boolean {
        val color = tint?.getColorForState(state, paint.color) ?: return false
        if (color == paint.color) return false
        paint.color = color
        invalidateSelf()
        return true
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(filter: ColorFilter?) {
        paint.colorFilter = filter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        const val BARS = 4

        /** Height of bar [i] of 24: two waves of different speed, so the pattern does not look like a loop. */
        fun height(i: Int, now: Long): Float {
            val t = now / 1000.0 * 2 * PI
            val wave = 0.6 * sin(t * 1.3 + i * 1.7) + 0.4 * sin(t * 2.1 + i * 2.9)
            return (11 + 6 * wave).toFloat()
        }
    }
}

/** One icon turns into another: the old one shrinks away while the new one grows, both turning. */
internal class IconMorphDrawable(private val from: Drawable, val to: Drawable) : Drawable() {
    private val start = SystemClock.uptimeMillis()

    override fun draw(canvas: Canvas) {
        val t = ((SystemClock.uptimeMillis() - start) / DURATION_MS).coerceIn(0f, 1f)
        val eased = 1 - (1 - t) * (1 - t)
        if (t < 1f) part(canvas, from, 1 - eased, 90 * eased)
        part(canvas, to, eased, 90 * (eased - 1))
        if (t < 1f) invalidateSelf()
    }

    private fun part(canvas: Canvas, icon: Drawable, scale: Float, turn: Float) {
        if (scale <= 0f) return
        canvas.save()
        canvas.rotate(turn, bounds.exactCenterX(), bounds.exactCenterY())
        canvas.scale(scale, scale, bounds.exactCenterX(), bounds.exactCenterY())
        icon.draw(canvas)
        canvas.restore()
    }

    override fun onBoundsChange(bounds: Rect) {
        from.bounds = bounds
        to.bounds = bounds
    }

    override fun getIntrinsicWidth() = to.intrinsicWidth
    override fun getIntrinsicHeight() = to.intrinsicHeight

    override fun setTintList(tint: ColorStateList?) {
        from.setTintList(tint)
        to.setTintList(tint)
        invalidateSelf()
    }

    override fun isStateful() = to.isStateful

    override fun onStateChange(state: IntArray): Boolean {
        val old = from.setState(state)
        return to.setState(state) || old
    }

    override fun setAlpha(alpha: Int) {
        from.alpha = alpha
        to.alpha = alpha
    }

    override fun setColorFilter(filter: ColorFilter?) {
        from.colorFilter = filter
        to.colorFilter = filter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    private companion object {
        const val DURATION_MS = 220f
    }
}

package dev.vynkor.agent

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.R as MaterialR
import com.google.android.material.color.MaterialColors
import dev.vynkor.agent.databinding.PairGuideBinding

/** Runs the scene and lights up the step it is showing. */
internal fun PairGuideBinding.start(activity: AppCompatActivity) {
    val steps = listOf(step1, step2, step3)
    guideScene.onStep = { now ->
        steps.forEachIndexed { i, view -> view.animate().alpha(if (now == null || now == i) 1f else 0.45f).duration = 250 }
    }
    guideDownload.setOnClickListener { activity.openLink(CloudApi.ORIGIN) }
}

/**
 * How pairing goes, drawn as a loop: Devices is opened on the computer, the QR
 * code appears, the phone reads it. With animations off it shows the last scene.
 */
internal class PairGuideView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private fun color(attr: Int) = MaterialColors.getColor(this, attr)
    private val body = color(MaterialR.attr.colorSurfaceContainerHighest)
    private val screen = color(MaterialR.attr.colorSurfaceContainerLowest)
    private val quiet = color(MaterialR.attr.colorOutlineVariant)
    private val accent = color(androidx.appcompat.R.attr.colorPrimary)
    private val soft = color(MaterialR.attr.colorPrimaryContainer)
    private val ink = color(MaterialR.attr.colorOnSurface)
    private val onAccent = color(MaterialR.attr.colorOnPrimary)

    var onStep: (Int?) -> Unit = {}
    private var shownStep: Int? = -1
    private val startedAt = SystemClock.uptimeMillis()

    override fun onDraw(canvas: Canvas) {
        val moving = ValueAnimator.areAnimatorsEnabled()
        val t = if (moving) ((SystemClock.uptimeMillis() - startedAt) % LOOP_MS) / 1000f else 8.2f
        val step = if (!moving) null else if (t < 2.6f) 0 else if (t < 5.4f) 1 else 2
        if (step != shownStep) {
            shownStep = step
            post { onStep(step) }
        }
        // everything is laid out on a 320 x 190 stage
        val scale = minOf(width / 320f, height / 190f)
        canvas.save()
        canvas.translate((width - 320 * scale) / 2, (height - 190 * scale) / 2)
        canvas.scale(scale, scale)
        drawScene(canvas, t)
        canvas.restore()
        if (moving) postInvalidateOnAnimation()
    }

    private fun drawScene(canvas: Canvas, t: Float) {
        val phoneIn = ease((t - 5.4f) / 0.7f) * (1 - ease((t - 9.4f) / 0.5f))
        val away = -34f * phoneIn
        canvas.save()
        canvas.translate(away, 0f)
        drawComputer(canvas, t)
        canvas.restore()
        if (phoneIn > 0f) {
            canvas.save()
            canvas.translate(110f * (1 - phoneIn), 0f)
            paint.color = ink
            drawPhone(canvas, t, phoneIn)
            canvas.restore()
        }
    }

    private fun drawComputer(canvas: Canvas, t: Float) {
        box(canvas, 50f, 12f, 270f, 158f, 12f, body)
        box(canvas, 57f, 19f, 263f, 151f, 7f, screen)
        box(canvas, 26f, 160f, 294f, 171f, 5.5f, body)
        // the menu on the left; Devices is the fifth line, as in the app
        for (i in 0..5) {
            val y = 32f + i * 18f
            val chosen = i == 4 && t > 1.5f
            if (chosen) box(canvas, 63f, y - 6f, 117f, y + 8f, 7f, soft)
            box(canvas, 69f, y - 2f, 75f, y + 4f, 3f, if (chosen) accent else quiet)
            box(canvas, 80f, y - 1f, if (i % 2 == 0) 108f else 101f, y + 3f, 2f, if (chosen) accent else quiet)
        }
        val devices = ease((t - 1.6f) / 0.4f)
        val qr = ease((t - 4.0f) / 0.5f)
        if (devices < 1f) lines(canvas, 1f - devices)
        if (devices > 0f && qr < 1f) button(canvas, devices * (1 - qr), pressed = t in 3.5f..3.8f)
        if (qr > 0f) code(canvas, 190f, 85f, 88f * (0.8f + 0.2f * qr), qr)
        when {
            t < 2.2f -> cursor(canvas, 180f, 130f, 96f, 106f, ease((t - 0.4f) / 0.9f), clicked = t in 1.4f..1.7f)
            t < 4.2f -> cursor(canvas, 96f, 106f, 200f, 92f, ease((t - 2.4f) / 0.9f), clicked = t in 3.5f..3.8f)
        }
    }

    private fun lines(canvas: Canvas, alpha: Float) {
        listOf(210f, 238f, 226f, 200f).forEachIndexed { i, right ->
            box(canvas, 132f, 40f + i * 16f, right, 46f + i * 16f, 3f, quiet, alpha)
        }
    }

    private fun button(canvas: Canvas, alpha: Float, pressed: Boolean) {
        val inset = if (pressed) 2f else 0f
        box(canvas, 146f + inset, 72f + inset, 234f - inset, 98f - inset, 13f, accent, alpha)
        box(canvas, 164f, 83f, 216f, 87f, 2f, onAccent, alpha)
    }

    private fun cursor(canvas: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, way: Float, clicked: Boolean) {
        val x = x0 + (x1 - x0) * way
        val y = y0 + (y1 - y0) * way
        if (clicked) disc(canvas, x, y, 12f, accent, 0.25f)
        disc(canvas, x, y, 5.5f, screen)
        disc(canvas, x, y, 4.2f, ink)
    }

    /** Looks like a code, reads as nothing: always dark on white, as a real one. */
    private fun code(canvas: Canvas, cx: Float, cy: Float, size: Float, alpha: Float) {
        val left = cx - size / 2
        val top = cy - size / 2
        box(canvas, left - 6f, top - 6f, left + size + 6f, top + size + 6f, 8f, Color.WHITE, alpha)
        val cell = size / MODULES
        for (row in 0 until MODULES) for (col in 0 until MODULES) {
            if (!dark(row, col)) continue
            val x = left + col * cell
            val y = top + row * cell
            box(canvas, x, y, x + cell + 0.2f, y + cell + 0.2f, 0f, CODE, alpha)
        }
    }

    private fun dark(row: Int, col: Int): Boolean {
        val r = if (row > MODULES / 2) MODULES - 1 - row else row
        val c = if (col > MODULES / 2) MODULES - 1 - col else col
        val corner = r < 8 && c < 8 && !(row > MODULES / 2 && col > MODULES / 2)
        if (corner) {
            if (r == 7 || c == 7) return false
            return r == 0 || r == 6 || c == 0 || c == 6 || (r in 2..4 && c in 2..4)
        }
        return (row * 7 + col * 13 + row * col * 5) % 11 < 5
    }

    private fun drawPhone(canvas: Canvas, t: Float, alpha: Float) {
        box(canvas, 216f, 34f, 300f, 184f, 15f, ink, alpha)
        box(canvas, 220f, 38f, 296f, 180f, 12f, screen, alpha)
        code(canvas, 258f, 98f, 46f, alpha)
        val scanned = ease((t - 8.0f) / 0.4f)
        if (scanned <= 0f) {
            val wave = (1 - kotlin.math.cos((t - 6.1f).coerceAtLeast(0f) * 3.3f)) / 2
            val y = 68f + 60f * wave
            box(canvas, 228f, y - 1.2f, 288f, y + 1.2f, 1.2f, accent, alpha)
        } else {
            disc(canvas, 258f, 98f, 24f * scanned, accent, alpha)
            paint.color = onAccent
            paint.alpha = (255 * scanned * alpha).toInt()
            paint.strokeWidth = 4.5f
            paint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(247.5f, 98.5f, 255f, 106f, paint)
            canvas.drawLine(255f, 106f, 269f, 91f, paint)
        }
        box(canvas, 236f, 150f, 280f, 164f, 7f, soft, alpha)
    }

    private fun box(c: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, color: Int, alpha: Float = 1f) {
        paint.color = color
        paint.alpha = (255 * alpha.coerceIn(0f, 1f)).toInt()
        rect.set(l, t, r, b)
        c.drawRoundRect(rect, radius, radius, paint)
    }

    private fun disc(c: Canvas, x: Float, y: Float, radius: Float, color: Int, alpha: Float = 1f) {
        paint.color = color
        paint.alpha = (255 * alpha.coerceIn(0f, 1f)).toInt()
        c.drawCircle(x, y, radius, paint)
    }

    /** Smooth 0..1. */
    private fun ease(x: Float): Float = x.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }

    private companion object {
        const val LOOP_MS = 10_000L
        const val MODULES = 25
        const val CODE = 0xFF1E1518.toInt()
    }
}

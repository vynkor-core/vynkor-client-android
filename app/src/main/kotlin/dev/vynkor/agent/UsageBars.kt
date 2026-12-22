package dev.vynkor.agent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.google.android.material.color.MaterialColors

/** Credits per day as thin bars; touching one picks the day for the caption above. */
internal class UsageBars @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bar = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
    private val rest = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
    private val rect = RectF()
    private var values: List<Long> = emptyList()
    private var picked = -1
    var onPick: (Int?) -> Unit = {}

    fun show(credits: List<Long>) {
        values = credits
        picked = -1
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (values.isEmpty()) return
        val slot = width / values.size.toFloat()
        val barWidth = minOf(slot - 2 * dp, 16 * dp)
        val top = maxOf(values.max(), 1L)
        val base = height - 1 * dp
        paint.color = rest
        canvas.drawRect(0f, base, width.toFloat(), height.toFloat(), paint)
        values.forEachIndexed { i, value ->
            if (value <= 0) return@forEachIndexed
            val tall = maxOf(3 * dp, (base - 4 * dp) * value / top)
            val left = slot * i + (slot - barWidth) / 2
            paint.color = bar
            paint.alpha = if (picked < 0 || picked == i) 255 else 90
            // rounded at the data end, square on the baseline
            canvas.save()
            canvas.clipRect(left, base - tall, left + barWidth, base)
            rect.set(left, base - tall, left + barWidth, base + 8 * dp)
            canvas.drawRoundRect(rect, 4 * dp, 4 * dp, paint)
            canvas.restore()
        }
    }

    @Suppress("ClickableViewAccessibility") // the caption and the list below carry the same numbers
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (values.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                val next = (event.x / width * values.size).toInt().coerceIn(values.indices)
                if (next != picked) {
                    picked = next
                    onPick(next)
                    invalidate()
                }
            }
        }
        return true
    }
}

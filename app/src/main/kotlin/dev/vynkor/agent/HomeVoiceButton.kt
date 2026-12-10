package dev.vynkor.agent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import kotlin.math.roundToInt
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors

/** The voice button's concentric surfaces scale with its available bounds. */
class HomeVoiceButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatImageButton(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rings = intArrayOf(
        ContextCompat.getColor(context, R.color.home_ring_outer),
        ContextCompat.getColor(context, R.color.home_ring_warm),
        MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer),
        MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary),
    )
    private val ringScales = floatArrayOf(1f, 0.82f, 0.63f, 0.31f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
        val maxSize = (248 * resources.displayMetrics.density).roundToInt()
        val size = minOf((availableWidth * 0.72f).roundToInt(), maxSize)
        val square = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
        super.onMeasure(square, square)
    }

    override fun onDraw(canvas: Canvas) {
        val centerX = width / 2f
        val centerY = height / 2f
        val radius = minOf(centerX, centerY)
        for (index in rings.indices) {
            paint.color = rings[index]
            canvas.drawCircle(centerX, centerY, radius * ringScales[index], paint)
        }
        super.onDraw(canvas)
    }
}

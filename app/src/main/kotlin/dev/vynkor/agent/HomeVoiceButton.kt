package dev.vynkor.agent

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.graphics.ColorUtils
import com.google.android.material.R as MaterialR
import com.google.android.material.color.MaterialColors
import kotlin.math.roundToInt

/**
 * Berry voice orb, proportions from the desktop CookieOrb (orb.slint, 176
 * units = outer radius here): surfaceContainerLow disc, primaryContainer
 * ring, scalloped cookie (tertiaryContainer, secondaryContainer at night),
 * surface core and the rounded-square mic key. Scales with available width.
 */
class HomeVoiceButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatImageButton(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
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
    private val keyRect = RectF()
    private var cookiePath = Path()

    init {
        keyPaint.color = key
        val shadow = ColorUtils.setAlphaComponent(key, 89)
        keyPaint.setShadowLayer(18f * resources.displayMetrics.density, 0f, 8f * resources.displayMetrics.density, shadow)
        paint.style = Paint.Style.FILL
    }

    private fun isNight(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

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
        cookiePath = CookieShape.path(w / 2f, h / 2f, radius * 0.636f, lobes = 9, depth = 0.0625f)
        val half = radius * 0.307f
        keyRect.set(w / 2f - half, h / 2f - half, w / 2f + half, h / 2f + half)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(cx, cy)
        paint.color = outer
        canvas.drawCircle(cx, cy, radius, paint)
        paint.color = ring
        canvas.drawCircle(cx, cy, radius * 0.852f, paint)
        paint.color = cookie
        canvas.drawPath(cookiePath, paint)
        paint.color = core
        canvas.drawCircle(cx, cy, radius * 0.443f, paint)
        val corner = keyRect.width() / 3f
        canvas.drawRoundRect(keyRect, corner, corner, keyPaint)
        super.onDraw(canvas)
    }
}

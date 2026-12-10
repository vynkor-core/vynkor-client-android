package dev.vynkor.agent

import android.graphics.Path
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Scalloped "cookie" outline behind the Home mic, as in the desktop orb. */
object CookieShape {
    /** Radius at [angle]: lobe peaks at radius*(1+depth), valleys at radius*(1-depth). */
    fun radiusAt(angle: Double, radius: Float, lobes: Int, depth: Float): Float =
        (radius * (1.0 + depth * cos(lobes * angle))).toFloat()

    /** Flat x,y pairs tracing one full turn in [steps] samples. */
    fun outline(cx: Float, cy: Float, radius: Float, lobes: Int, depth: Float, steps: Int): FloatArray {
        val points = FloatArray(steps * 2)
        for (i in 0 until steps) {
            val angle = 2 * PI * i / steps - PI / 2
            val r = radiusAt(angle + PI / 2, radius, lobes, depth)
            points[i * 2] = cx + (r * cos(angle)).toFloat()
            points[i * 2 + 1] = cy + (r * sin(angle)).toFloat()
        }
        return points
    }

    fun path(cx: Float, cy: Float, radius: Float, lobes: Int, depth: Float, steps: Int = 240): Path {
        val points = outline(cx, cy, radius, lobes, depth, steps)
        return Path().apply {
            moveTo(points[0], points[1])
            for (i in 2 until points.size step 2) lineTo(points[i], points[i + 1])
            close()
        }
    }
}

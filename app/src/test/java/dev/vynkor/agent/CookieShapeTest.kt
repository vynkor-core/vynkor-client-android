package dev.vynkor.agent

import kotlin.math.PI
import org.junit.Assert.assertEquals
import org.junit.Test

class CookieShapeTest {
    @Test
    fun lobePeaksSitOnTheOuterRadius() {
        assertEquals(110f, CookieShape.radiusAt(0.0, 100f, lobes = 10, depth = 0.1f), 1e-3f)
        assertEquals(110f, CookieShape.radiusAt(2 * PI / 10, 100f, lobes = 10, depth = 0.1f), 1e-3f)
    }

    @Test
    fun valleysSitBetweenLobes() {
        assertEquals(90f, CookieShape.radiusAt(PI / 10, 100f, lobes = 10, depth = 0.1f), 1e-3f)
    }

    @Test
    fun outlineClosesAndStaysWithinBounds() {
        val points = CookieShape.outline(cx = 50f, cy = 50f, radius = 40f, lobes = 9, depth = 0.06f, steps = 180)
        assertEquals(360, points.size)
        for (i in points.indices step 2) {
            val dx = points[i] - 50f
            val dy = points[i + 1] - 50f
            val r = kotlin.math.sqrt(dx * dx + dy * dy)
            assert(r <= 40f * 1.06f + 1e-3f && r >= 40f * 0.94f - 1e-3f) { "r=$r" }
        }
    }
}

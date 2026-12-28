package dev.vynkor.agent

import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.view.doOnPreDraw

/** How a message moves: growing from the send button when sent, a little closer while its menu is open. */
internal object BubbleMotion {
    private val settle = PathInterpolator(0.2f, 0f, 0f, 1f)

    fun fly(bubble: View) {
        bubble.doOnPreDraw {
            // no lower: the list would cut it off
            bubble.translationY = 12 * bubble.resources.displayMetrics.density
            bubble.pivotX = bubble.width.toFloat()
            bubble.pivotY = bubble.height.toFloat()
            bubble.scaleX = 0.4f
            bubble.scaleY = 0.4f
            bubble.animate().translationY(0f).scaleX(1f).scaleY(1f).setInterpolator(settle).setDuration(340).start()
        }
    }

    fun lift(bubble: View) {
        bubble.pivotX = bubble.width / 2f
        bubble.pivotY = bubble.height / 2f
        // a wide answer would run out of the screen
        val scale = if (bubble.width > bubble.rootView.width * 0.8f) 1.015f else 1.05f
        bubble.animate().scaleX(scale).scaleY(scale).setInterpolator(settle).setDuration(180).start()
    }

    fun drop(bubble: View) {
        bubble.animate().scaleX(1f).scaleY(1f).setInterpolator(settle).setDuration(220).start()
    }

    /** For a row that is about to show another message. */
    fun reset(bubble: View) {
        bubble.animate().cancel()
        bubble.translationY = 0f
        bubble.scaleX = 1f
        bubble.scaleY = 1f
    }
}

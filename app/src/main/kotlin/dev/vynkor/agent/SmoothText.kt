package dev.vynkor.agent

import android.animation.ValueAnimator
import android.os.SystemClock
import android.text.Spannable
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.widget.TextView
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lets the words of a growing text fade in one after another, however large
 * the portions it arrives in. The view always holds the whole text: words
 * still to come are transparent, so nothing is laid out again on the way and
 * selection, copying and screen readers see everything at once.
 *
 * Call [track] each time after the text of [view] was set.
 */
internal class SmoothText(
    private val view: TextView,
    /** While true the words wait: what holds the text is not on screen yet. */
    private val waits: () -> Boolean = { false },
    private val onDone: () -> Unit = {},
) {
    private class Word(val start: Int, val end: Int) : CharacterStyle(), UpdateAppearance {
        /** When it began to show; 0 while it waits. */
        var bornMs = 0L
        var alpha = 0f

        override fun updateDrawState(paint: TextPaint) {
            paint.alpha = (paint.alpha * alpha).roundToInt()
        }
    }

    private var key: Any? = null
    private val words = ArrayDeque<Word>()

    /** Words that start before it have begun to show. */
    private var front = 0f
    private var lastMs = 0L
    private val frame = Runnable(::tick)

    /** How much of the text can be seen. */
    val shown: Int get() = if (words.isEmpty()) view.length() else front.roundToInt()

    /** [newKey] names the text: while it stays, only what was added fades in; a new one starts at [from]. */
    fun track(newKey: Any, from: Int = 0) {
        val text = view.text as? Spannable
        if (text == null || !ValueAnimator.areAnimatorsEnabled()) {
            show()
            key = newKey
            front = view.length().toFloat()
            return
        }
        if (newKey != key) {
            clear()
            key = newKey
            front = from.toFloat()
        }
        val born = words.filter { it.bornMs > 0 }.associate { it.start to it.bornMs }
        clear()
        front = front.coerceIn(max(0, text.length - LONGEST).toFloat(), text.length.toFloat())
        val now = SystemClock.uptimeMillis()
        for ((start, end) in wordsOf(text)) {
            val bornMs = born[start] ?: 0L
            if (start < front && bornMs == 0L) continue
            val word = Word(start, end)
            word.bornMs = bornMs
            word.alpha = alphaAt(now, bornMs)
            words += word
            text.setSpan(word, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (words.isEmpty()) return
        if (lastMs == 0L) lastMs = now
        view.removeCallbacks(frame)
        view.postOnAnimation(frame)
    }

    /** Shows everything at once. */
    fun show() {
        clear()
        front = view.length().toFloat()
        lastMs = 0L
    }

    /** The view is about to show something else. */
    fun forget() {
        show()
        key = null
    }

    private fun clear() {
        view.removeCallbacks(frame)
        val text = view.text as? Spannable
        words.forEach { text?.removeSpan(it) }
        words.clear()
    }

    private fun tick() {
        val text = view.text as? Spannable ?: return show()
        val now = SystemClock.uptimeMillis()
        if (waits()) {
            lastMs = now
            view.postOnAnimation(frame)
            return
        }
        front = advance(front, text.length, (now - lastMs).coerceIn(1, 64) / 1000f)
        lastMs = now
        val left = words.iterator()
        for (word in left) {
            // typing moves the words, sending the message removes them
            val start = text.getSpanStart(word)
            val end = text.getSpanEnd(word)
            if (start < 0 || start == end) {
                left.remove()
                continue
            }
            if (start >= front) break
            if (word.bornMs == 0L) word.bornMs = now
            word.alpha = alphaAt(now, word.bornMs)
            // set again even at the same place: the view redraws a span only when it is told
            if (word.alpha < 1f) text.setSpan(word, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            else {
                text.removeSpan(word)
                left.remove()
            }
        }
        if (words.isNotEmpty()) {
            view.postOnAnimation(frame)
        } else {
            lastMs = 0L
            onDone()
        }
    }

    private fun alphaAt(now: Long, bornMs: Long) =
        if (bornMs == 0L) 0f else ((now - bornMs) / FADE_MS).coerceIn(0f, 1f)

    companion object {
        private const val FADE_MS = 260f

        /** Letters a second at the least, and the share of the waiting text shown a second. */
        private const val SLOWEST = 45f
        private const val SHARE = 2f

        /** More than this is never held back. */
        private const val LONGEST = 4000

        internal fun advance(front: Float, length: Int, seconds: Float): Float =
            min(length.toFloat(), front + max(SLOWEST, (length - front) * SHARE) * seconds)

        /** Start and end of each word; long runs without spaces, as in Chinese, are cut. */
        internal fun wordsOf(text: CharSequence): List<Pair<Int, Int>> {
            val found = mutableListOf<Pair<Int, Int>>()
            var start = -1
            for (i in 0..text.length) {
                val inside = i < text.length && !text[i].isWhitespace()
                val full = start >= 0 && i - start >= 12 && inside && !Character.isLowSurrogate(text[i])
                if (start >= 0 && (!inside || full)) {
                    found += start to i
                    start = -1
                }
                if (inside && start < 0) start = i
            }
            return found
        }
    }
}

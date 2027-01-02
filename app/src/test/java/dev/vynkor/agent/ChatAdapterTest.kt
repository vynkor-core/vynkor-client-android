package dev.vynkor.agent

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import dev.vynkor.agent.agent.ChatMessage
import dev.vynkor.agent.agent.UsedTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatAdapterTest {

    private fun adapter() = ChatAdapter(
        onMenu = { _, _ -> },
        onCopy = {},
        onSpeak = {},
    )

    /** The diff runs on a background thread and lands via the main looper. */
    private fun settle(adapter: ChatAdapter, expected: List<ChatMessage>) {
        val deadline = System.currentTimeMillis() + 5_000
        while (adapter.currentList != expected && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    // CD-03 on a phone: the stream ended, the live bubble was dropped by one
    // submit and the final reply appended before that diff landed — the
    // user saw the answer twice.
    @Test
    fun `append after a pending submit builds on the newer list`() {
        val adapter = adapter()
        val ask = ChatMessage("user", "poem?")
        val live = ChatMessage("assistant", "Here is", id = "live")
        val final = ChatMessage("assistant", "Here is a poem")

        adapter.submit(listOf(ask, live))
        adapter.submit(listOf(ask))
        adapter.append(final)

        settle(adapter, listOf(ask, final))
        assertEquals(listOf(ask, final), adapter.currentList)
    }

    /** Binds [message] into a real row and returns its root view. */
    private fun bindRow(adapter: ChatAdapter, message: ChatMessage): View {
        val ctx = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_Vynkor)
        adapter.submit(listOf(message))
        settle(adapter, listOf(message))
        val holder = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        adapter.onBindViewHolder(holder, 0)
        return holder.itemView
    }

    // A footer on a still-growing answer copies or speaks half of it.
    @Test
    fun `live bubble has no footer, a finished reply does`() {
        val adapter = adapter().apply { liveId = "live" }
        val live = bindRow(adapter, ChatMessage("assistant", "Here is", id = "live"))
        assertEquals(View.GONE, live.findViewById<View>(R.id.footerRow).visibility)
        val done = bindRow(adapter, ChatMessage("assistant", "Here is a poem"))
        assertEquals(View.VISIBLE, done.findViewById<View>(R.id.footerRow).visibility)
    }

    @Test
    @Config(qualifiers = "ru")
    fun `an answer shows the plugins it came from and, on a tap, what they did`() {
        val tools = listOf(
            UsedTool("weather_now"), UsedTool("tg_send_message", ok = false), UsedTool("weather_forecast"),
            UsedTool("my-phone.battery"), UsedTool("odd_thing"),
        )
        val row = bindRow(adapter(), ChatMessage("assistant", "Done", tools = tools))
        assertEquals(View.VISIBLE, row.findViewById<View>(R.id.usedRow).visibility)
        val chips = row.findViewById<ViewGroup>(R.id.usedChips)
        assertEquals(listOf("Погода", "Telegram", "my-phone", "odd"), (0 until chips.childCount).map { (chips.getChildAt(it) as TextView).text.toString() })
        val details = row.findViewById<TextView>(R.id.usedDetails)
        assertEquals(View.GONE, details.visibility)
        chips.getChildAt(1).performClick()
        assertEquals(View.VISIBLE, details.visibility)
        val lines = details.text.lines()
        assertEquals("Погода: Смотреть погоду, Смотреть прогноз", lines[0])
        assertEquals("Telegram: Отправить сообщение. Не получилось", lines[1])
        chips.getChildAt(0).performClick()
        assertEquals(View.GONE, details.visibility)
        val plain = bindRow(adapter(), ChatMessage("assistant", "Hello"))
        assertEquals(View.GONE, plain.findViewById<View>(R.id.usedRow).visibility)
    }

    // Poems lost their line breaks: CommonMark joins single-newline lines.
    @Test
    fun `single newlines stay line breaks`() {
        val row = bindRow(adapter(), ChatMessage("assistant", "Roses are red,\nviolets are blue"))
        val text = row.findViewById<TextView>(R.id.messageText).text.toString()
        assertTrue(text, text.contains("red,\nviolets"))
    }

    // Matcher.appendReplacement(StringBuilder) is Android 14+: a code block crashed the chat on 13.
    @Test
    @Config(sdk = [33])
    fun `a code block gets one copy link on Android 13`() {
        val marked = ChatAdapter.withCopyMarkers("a\n```kotlin\nval x = \"$1\"\n```\nb", "Copy")
        assertEquals(1, Regex("vynkor-copy://").findAll(marked).count())
        assertTrue(marked, marked.contains("```\n[⧉ Copy](vynkor-copy://"))
        assertTrue(marked, marked.contains("$1") && marked.endsWith("\nb"))
    }

    @Test
    fun `an answer is revealed without raw markdown`() {
        val message = ChatMessage("assistant", "## Title\n\nSome **bold** words here")
        val adapter = adapter()
        val row = bindRow(adapter, message)
        adapter.startTyping(message)
        val holder = adapter.onCreateViewHolder(FrameLayout(row.context), 0)
        adapter.onBindViewHolder(holder, 0)
        val view = holder.itemView.findViewById<TextView>(R.id.messageText)
        val text = view.text as Spanned
        // whole at once for a screen reader, but every word still see-through
        assertEquals("Title\n\nSome bold words here", text.toString().trim())
        val paint = TextPaint().apply { alpha = 255 }
        text.getSpans(text.length - 2, text.length - 1, UpdateAppearance::class.java)
            .filterIsInstance<CharacterStyle>().forEach { it.updateDrawState(paint) }
        assertEquals(0, paint.alpha)
    }

    @Test
    fun `a growing text hides only its new words and forgets what was sent`() {
        // animation frames come only to a view on screen
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val view = TextView(activity).also(activity::setContentView)
        fun set(text: String) = view.setText(text, TextView.BufferType.SPANNABLE)
        fun hidden() = (view.text as Spanned).let { t ->
            t.getSpans(0, t.length, UpdateAppearance::class.java).map { t.substring(t.getSpanStart(it), t.getSpanEnd(it)) }
        }
        val smooth = SmoothText(view)
        set("I said this")
        smooth.track("a", from = 7)
        assertEquals(listOf("this"), hidden())
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(3))
        assertEquals(emptyList<String>(), hidden())
        set("I said this and more")
        smooth.track("a")
        assertEquals(listOf("and", "more"), hidden())
        set("")
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        set("typed later")
        assertEquals(emptyList<String>(), hidden())
    }
}

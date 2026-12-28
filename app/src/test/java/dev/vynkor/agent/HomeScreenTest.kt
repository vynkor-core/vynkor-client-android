package dev.vynkor.agent

import dev.vynkor.agent.HomeVoiceButton.Mode
import dev.vynkor.agent.SpeechMeter.Verdict
import dev.vynkor.agent.agent.HostSkills
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeScreenTest {

    private fun tone(amplitude: Float) = FloatArray(640) { amplitude * sin(it * 0.2f) }

    /** Feeds [ms] of sound; the first verdict other than GOING, or GOING. */
    private fun SpeechMeter.feed(amplitude: Float, ms: Int): Verdict {
        repeat(ms / 40) { add(tone(amplitude)).let { v -> if (v != Verdict.GOING) return v } }
        return Verdict.GOING
    }

    @Test
    fun `a question ends after a pause, not between words`() {
        val meter = SpeechMeter()
        assertEquals(Verdict.GOING, meter.feed(0.001f, 800))
        assertEquals(Verdict.GOING, meter.feed(0.2f, 1200))
        assertTrue(meter.level > 0.5f)
        assertEquals(Verdict.GOING, meter.feed(0.001f, 1200))
        assertEquals(Verdict.GOING, meter.feed(0.2f, 600))
        assertEquals(Verdict.FINISHED, meter.feed(0.001f, 1600))
    }

    @Test
    fun `steady noise of a fan is not a voice`() {
        val meter = SpeechMeter()
        assertEquals(Verdict.NOTHING_SAID, meter.feed(0.006f, 20_000))
        assertTrue(meter.level < 0.2f)
    }

    @Test
    fun `complete silence gives up on its own`() {
        assertEquals(Verdict.NOTHING_SAID, SpeechMeter().feed(0f, 9_000))
    }

    @Test
    fun `suggestions never need a missing plugin`() {
        val skills = setOf("weather_now", "task_list")
        for (hour in 0..23) for (seed in 0L..20L) {
            val picked = Suggestions.pick(skills, tools = true, hour = hour, seed = seed)
            assertTrue("hour $hour", picked.size in 2..4)
            assertEquals(picked.size, picked.distinct().size)
            assertTrue(picked.all { it.needs.isEmpty() || it.needs.any(skills::contains) })
            assertFalse(picked.any { it.text == R.string.suggest_mail })
            assertTrue(picked.any { it.needs.isEmpty() })
            assertTrue(picked.all { hour in it.hours })
        }
    }

    @Test
    fun `a bare model or an unknown computer gets general questions only`() {
        val skills = setOf("email_list", "event_list")
        assertTrue(Suggestions.pick(skills, tools = false, hour = 9, seed = 1).all { it.needs.isEmpty() })
        assertTrue(Suggestions.pick(null, tools = true, hour = 9, seed = 1).all { it.needs.isEmpty() })
        assertTrue((0L..20L).any { s -> Suggestions.pick(skills, true, 9, s).any { it.text == R.string.suggest_mail } })
    }

    @Test
    fun `plugin list becomes a set of actions, sleeping plugins included`() {
        val json = """[{"plugin_id":"email","state":"dormant","actions":["email_list","email_read"]},
            {"plugin_id":"x","state":"registered","actions":[]},{"plugin_id":"notes","state":"registered","actions":["note_list"]}]"""
        assertEquals(setOf("email_list", "email_read", "note_list"), HostSkills.parse(json))
    }

    @Test
    fun `the orb comes to rest after a conversation`() {
        val motion = OrbMotion()
        repeat(60) { assertTrue(motion.step(0.016f, Mode.LISTENING, 0.9f)) }
        assertTrue(motion.cookie > 1.1f)
        repeat(60) { motion.step(0.016f, Mode.SPEAKING, 0f) }
        var frames = 0
        while (motion.step(0.016f, Mode.IDLE, 0f)) assertTrue("still moving", ++frames < 300)
        assertEquals(1f, motion.cookie, 0.03f)
    }

    @Test
    fun `nothing in the orb outgrows its disc`() {
        for (mode in Mode.entries) {
            val motion = OrbMotion()
            motion.kick()
            repeat(600) {
                motion.step(0.016f, mode, 1f)
                assertTrue("$mode ${motion.cookie} ${motion.depth}", 0.636f * motion.cookie * (1 + motion.depth) < 0.852f)
                assertTrue("$mode ${motion.key}", motion.key in 0.8f..1.2f)
            }
        }
    }

    @Test
    fun `waiting text is shown sooner the more there is of it`() {
        assertEquals(10f + 4.5f, SmoothText.advance(10f, 15, 0.1f), 0.01f)
        assertEquals(15f, SmoothText.advance(14f, 15, 0.1f), 0.01f)
        assertTrue(SmoothText.advance(0f, 2000, 0.1f) >= 400f)
        assertEquals(listOf(0 to 2, 3 to 7), SmoothText.wordsOf("Hi you?\n"))
        assertEquals(listOf(0 to 12, 12 to 14), SmoothText.wordsOf("字".repeat(14)))
    }

    @Test
    fun `today keeps what is not over and only today's all-day events`() {
        val today = LocalDate.of(2026, 12, 22)
        fun utc(day: Int, hour: Int = 0) = LocalDate.of(2026, 12, day).atTime(hour, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        fun event(title: String, from: Long, to: Long, allDay: Boolean = false) = TodayEvent(1, title, "", from, to, allDay)
        val now = utc(22, 12)
        val kept = TodayEvents.relevant(
            listOf(
                event("later", utc(22, 15), utc(22, 16)),
                event("over", utc(22, 9), utc(22, 10)),
                event("going on", utc(22, 11), utc(22, 13)),
                event("holiday", utc(22), utc(23), allDay = true),
                event("tomorrow", utc(23), utc(24), allDay = true),
                event("yesterday", utc(21), utc(22), allDay = true),
                event("later", utc(22, 15), utc(22, 16)),
            ),
            now, today,
        )
        assertEquals(listOf("holiday", "going on", "later"), kept.map { it.title })
    }
}

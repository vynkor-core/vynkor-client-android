package dev.vynkor.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechTranscriptTest {
    private fun words(vararg w: String) = w.joinToString(",", "[", "]") { """{"text":"$it","start":0.1,"end":0.2}""" }

    @Test
    fun `the open sentence is replaced and the final words stay`() {
        val t = SpeechTranscript()
        t.apply("""[{"type":"partial","open":${words("Привет")},"tail":${words("мир")}}]""")
        assertEquals("Привет мир", t.toString())
        t.apply("""[{"type":"partial","open":${words("Привет,", "Мира.")},"tail":[]}]""")
        assertEquals("Привет, Мира.", t.toString())
        t.apply("""[{"type":"commit","words":${words("Привет,", "Мира!")}},{"type":"eou","at":1.0,"p":0.9}]""")
        t.apply("""[{"type":"partial","open":[],"tail":${words("Как")}}]""")
        assertEquals("Привет, Мира! Как", t.toString())
        t.apply("[]")
        assertEquals("Привет, Мира! Как", t.toString())
    }

    @Test
    fun `joined words have no space before them`() {
        val t = SpeechTranscript()
        t.apply("""[{"type":"commit","words":[{"text":"你"},{"text":"好","join":true}]}]""")
        t.apply("""[{"type":"partial","open":[{"text":"吗","join":true}],"tail":[]}]""")
        assertEquals("你好吗", t.toString())
    }
}

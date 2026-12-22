package dev.vynkor.agent.agent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAudioTest {

    @Test
    fun `long audio is cut in the pause and nothing is lost`() {
        val rate = 1000
        // 25 s of sound with a pause at 8.0-8.5 s, limit 10 s
        val pcm = ShortArray(25 * rate) { if (it in 8000 until 8500) 0 else 1000 }
        val parts = VoiceSplit.audio(pcm, rate, 10)
        assertTrue(parts.first().size in 8000..8500)
        assertTrue(parts.all { it.size <= 10 * rate })
        assertArrayEquals(pcm, parts.reduce { a, b -> a + b })
    }

    @Test
    fun `short audio stays whole`() {
        val pcm = ShortArray(100)
        assertEquals(listOf(pcm), VoiceSplit.audio(pcm, 1000, 10))
    }

    @Test
    fun `text is cut after a sentence, then at a space, then anywhere`() {
        assertEquals(listOf("One two.", "Three four"), VoiceSplit.text("One two. Three four", 12))
        assertEquals(listOf("one two", "three"), VoiceSplit.text("one two three", 9))
        assertEquals(listOf("abcd", "ef"), VoiceSplit.text("abcdef", 4))
        assertEquals(emptyList<String>(), VoiceSplit.text("  ", 4))
    }

    @Test
    fun `emoji are not torn apart`() {
        val parts = VoiceSplit.text("a😀😀", 2)
        assertEquals("a😀😀", parts.joinToString(""))
        assertFalse(parts.any { it.last().isHighSurrogate() })
    }

    @Test
    fun `markdown is spoken without its symbols`() {
        val text = Speakable.of("# Plan\n- **buy** [milk](https://a.example)\n```kt\nval x = 1\n```\nuse `ls` and *go*, 2 * 3")
        assertEquals("Plan\nbuy milk\nuse ls and go, 2 * 3", text)
    }

    @Test
    fun `russian text is told apart`() {
        assertTrue(Speakable.isCyrillic("Привет, это Vynkor"))
        assertFalse(Speakable.isCyrillic("Hello, мир and everyone"))
        assertFalse(Speakable.isCyrillic("123"))
    }
}

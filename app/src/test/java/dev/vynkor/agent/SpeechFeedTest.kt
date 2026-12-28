package dev.vynkor.agent

import dev.vynkor.agent.agent.SpeechFeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeechFeedTest {
    /** Written letter by letter, as the worst stream would. */
    private fun parts(answer: String): List<String> {
        val feed = SpeechFeed()
        val parts = answer.indices.mapNotNull { feed.next(answer.substring(0, it + 1)) }.toMutableList()
        feed.rest(answer)?.takeIf { it.isNotEmpty() }?.let { parts += it }
        assertEquals(answer, parts.joinToString(""))
        return parts
    }

    @Test
    fun `the first sentence goes out before the second is written`() {
        assertEquals(
            listOf("Сегодня будет дождь. ", "Возьмите зонт! ", "И куртку"),
            parts("Сегодня будет дождь. Возьмите зонт! И куртку"),
        )
    }

    @Test
    fun `a very short start waits for more`() {
        assertEquals(listOf("Да. Завтра в десять утра. ", "Ок"), parts("Да. Завтра в десять утра. Ок"))
    }

    @Test
    fun `numbers of a list, initials and open marks are not ends`() {
        assertEquals(
            listOf("Вот список на сегодня:\n", "1. Врач, т. е. стоматолог\n", "2. **Созвон. Важно.** ", "Всё"),
            parts("Вот список на сегодня:\n1. Врач, т. е. стоматолог\n2. **Созвон. Важно.** Всё"),
        )
    }

    @Test
    fun `code is never cut`() {
        assertEquals(
            listOf("Запустите такую команду:\n", "```sh\necho a. b\nls\n```\n", "Готово"),
            parts("Запустите такую команду:\n```sh\necho a. b\nls\n```\nГотово"),
        )
    }

    @Test
    fun `an answer finished without its last space is not read again`() {
        val feed = SpeechFeed()
        feed.next("Сегодня будет дождь. ")
        assertEquals("", feed.rest("Сегодня будет дождь."))
    }

    @Test
    fun `another answer is not continued`() {
        val feed = SpeechFeed()
        feed.next("Сегодня будет дождь. Возьмите")
        assertNull(feed.next("Извините, ошибка. Попробуйте ещё"))
        assertNull(feed.rest("Извините, ошибка."))
    }
}

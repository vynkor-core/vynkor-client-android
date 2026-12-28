package dev.vynkor.agent

import dev.vynkor.agent.agent.Chat
import dev.vynkor.agent.agent.PlainText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMenusTest {
    @Test
    fun `pinned chats have a header of their own, whatever their day`() {
        val rows = listOf(
            ChatRow(Chat(id = "a", updatedAt = 1, pinned = true), null),
            ChatRow(Chat(id = "b", updatedAt = 3, pinned = true), null),
            ChatRow(Chat(id = "c", updatedAt = 3), null),
            ChatRow(Chat(id = "d", updatedAt = 1), null),
        )
        val shown = DrawerItem.build(rows, "Pinned") { "day $it" }.map {
            when (it) {
                is DrawerItem.Header -> it.label
                is DrawerItem.ChatEntry -> it.row.chat.id
            }
        }
        assertEquals(listOf("Pinned", "a", "b", "day 3", "c", "day 1", "d"), shown)
    }

    @Test
    fun `sound bars stay inside their icon and move`() {
        val heights = (0L..5_000L step 16).map { SoundBarsDrawable.height(1, it) }
        assertTrue(heights.all { it in 3f..20f })
        assertTrue(heights.max() - heights.min() > 8f)
    }

    @Test
    fun `text to select has no markdown signs but keeps code`() {
        val answer = "## Plan\n\nIn the **calendar**, see [site](https://a.b) and `x**y**z`:\n" +
            "| Time | What |\n|---|:---:|\n| 10:00 | Call |\n> Rain\n```sh\n# comment | **a**\n```\n1. 2 * 3 * 4"
        assertEquals(
            "Plan\n\nIn the calendar, see site (https://a.b) and x**y**z:\n" +
                "Time · What\n10:00 · Call\nRain\n# comment | **a**\n1. 2 * 3 * 4",
            PlainText.of(answer),
        )
    }
}

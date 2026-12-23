package dev.vynkor.agent.agent

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HostNoticesTest {
    private fun reply(more: Int, vararg notes: Pair<String, String>) = JSONObject()
        .put("cursor", "9-9").put("more", more)
        .put("notifications", JSONArray(notes.map { JSONObject().put("title", it.first).put("message", it.second) }))
        .toString()

    @Test
    fun `new ones are shown in order and empty ones are not`() {
        val page = HostNotices.parse(reply(0, "Reminder" to "Tea", " " to "", "" to "Bare"))
        assertEquals("9-9", page.cursor)
        assertEquals(listOf(HostNotices.Notice("Reminder", "Tea"), HostNotices.Notice("", "Bare")), page.shown)
        assertEquals(0, page.older)
    }

    @Test
    fun `after a long pause only the last three and a count`() {
        val page = HostNotices.parse(reply(4, *Array(5) { "T" to "$it" }))
        assertEquals(listOf("2", "3", "4"), page.shown.map { it.text })
        assertEquals(6, page.older)
    }

    @Test
    fun `an answer without a cursor is no feed`() {
        assertThrows(JSONException::class.java) { HostNotices.parse("""{"notifications":[]}""") }
    }
}

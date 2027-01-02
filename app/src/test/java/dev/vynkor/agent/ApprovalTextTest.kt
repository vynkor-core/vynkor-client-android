package dev.vynkor.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ApprovalTextTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun body(params: String?) = ApprovalText.body(context, "email_send", params).toString()

    @Test
    fun `every argument is shown, the known ones first`() {
        val text = body("""{"zeta":1,"body":"Привет","to":"a@b.c","bcc":"x@y.z"}""")
        val order = listOf("Кому\na@b.c", "Скрытая копия\nx@y.z", "Текст\nПривет", "zeta\n1").map { text.indexOf(it) }
        assertTrue(text, order.none { it < 0 } && order == order.sorted())
    }

    @Test
    fun `hidden and reordering characters are dropped, a cut is announced`() {
        assertEquals("ab.txt", ApprovalText.clean("a\u202Eb\u200B.txt\u0007"))
        assertTrue(body("""{"body":"${"x".repeat(1600)}"}""").contains("100"))
    }

    @Test
    fun `changes of settings read as old and new, anything odd is shown whole`() {
        val text = body("""{"changes":[{"key":"cache_secs","from":60,"to":600},{"key":"lat","from":null,"to":"41.31"}],"plugin":"weather"}""")
        assertTrue(text, text.contains("cache_secs: 60 → 600\nlat: не задано → 41.31"))
        assertEquals("Изменить настройки плагина?", ApprovalText.title(context, "plugin_settings_set"))
        val odd = body("""{"changes":[{"key":"a","from":1,"to":2,"extra":"look"}]}""")
        assertTrue(odd, odd.contains("look"))
    }

    @Test
    fun `unknown details are said to be unknown`() {
        assertTrue(body(null).contains("неизвестны"))
        assertTrue(ApprovalText.title(context, "my_tool").contains("my_tool"))
    }
}

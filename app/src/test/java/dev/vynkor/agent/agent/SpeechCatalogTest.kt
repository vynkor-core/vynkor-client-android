package dev.vynkor.agent.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.Locale
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeechCatalogTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sha = "a".repeat(64)

    private fun file(size: Long = 3, host: String = "https://dl.vynkor.win/") =
        """"url":"${host}android/stt/x/model.tzf","size":$size,"sha256":"$sha""""

    private fun pack(id: String, langs: String, engine: Int = 10, rest: String = file()) =
        """{"id":"$id","engine":$engine,"langs":[$langs],$rest}"""

    private fun catalog(vararg packs: String) = """{"vad":{${file()}},"packs":[${packs.joinToString(",")}]}"""

    @Test
    fun `the built-in list is valid and offers every language once`() {
        val built = SpeechCatalog.builtIn(context)
        assertTrue(built.langs.containsAll(listOf("en", "ru", "uk", "uz-Latn", "uz-Cyrl")))
        assertEquals(built.packs.sumOf { it.langs.size }, built.langs.size)
        for (lang in built.langs) {
            val name = Locale.forLanguageTag(lang).getDisplayName(Locale.ENGLISH)
            assertFalse("$lang has no name", name.isBlank() || name.equals(lang, ignoreCase = true))
        }
    }

    @Test
    fun `the phone's language picks the model, script included`() {
        val c = SpeechCatalog.parse(catalog(pack("a", "\"en\",\"ru\""), pack("b", "\"uz-Latn\",\"uz-Cyrl\""), pack("c", "\"he\"")))
        assertEquals("ru", c.langFor(listOf(Locale("ru", "RU"))))
        assertEquals("uz-Latn", c.langFor(listOf(Locale("uz"))))
        assertEquals("uz-Cyrl", c.langFor(listOf(Locale.forLanguageTag("uz-Cyrl-UZ"))))
        assertEquals("ru", c.langFor(listOf(Locale("eo"), Locale("ru"))))
        assertEquals("he", c.langFor(listOf(Locale("iw"))))
        assertEquals("en", c.langFor(listOf(Locale("eo"))))
    }

    @Test
    fun `packs for a newer engine are skipped`() {
        val c = SpeechCatalog.parse(catalog(pack("new", "\"ru\"", engine = 11), pack("old", "\"ru\"")))
        assertEquals("old", c.packFor("ru")?.id)
        assertThrows(JSONException::class.java) { SpeechCatalog.parse(catalog(pack("new", "\"ru\"", engine = 11))) }
    }

    @Test
    fun `other hosts and names that leave the directory are refused`() {
        for (bad in listOf(
            pack("..", "\"ru\""), pack("a/b", "\"ru\""), pack("a", ""),
            pack("a", "\"ru\"", rest = file(host = "https://example.com/")), pack("a", "\"ru\"", rest = file(size = 0)),
        )) assertThrows(bad, JSONException::class.java) { SpeechCatalog.parse(catalog(bad)) }
    }

    @Test
    fun `a model on the phone stays in use after the list names a newer one`() {
        val pack = SpeechCatalog.parse(catalog(pack("ru-old", "\"ru\""))).packs.single()
        val target = SpeechModel.file(context, pack)
        target.parentFile!!.mkdirs()
        target.writeBytes(ByteArray(3))
        File(target.parentFile, "pack.json").writeText(pack.toJson().toString())
        SpeechModel.vadFile(context).writeBytes(ByteArray(3))
        SpeechModel.setLang(context, "ru")
        assertEquals("ru-old", SpeechModel.pack(context)?.id)
        assertTrue(SpeechModel.installed(context))
        SpeechModel.delete(context)
        assertFalse(SpeechModel.installed(context))
        assertNull(target.parentFile!!.listFiles())
    }
}

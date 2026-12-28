package dev.vynkor.agent.agent

import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneVoicesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `every voice has a pack on our server`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals(setOf("libonnxruntime.so", "libsherpa-onnx-jni.so"), PhoneVoices.engine(context).libs.keys)
        for (voice in PhoneVoice.entries) {
            val pack = PhoneVoices.pack(context, voice)
            assertTrue(pack.file.url, pack.file.url == "https://dl.vynkor.win/android/tts/${pack.id}/voice.zip")
            assertTrue(pack.file.sha256.startsWith(pack.id.substringAfterLast('-')))
            assertFalse(PhoneVoices.installed(context, voice))
            assertEquals(pack.file.size + PhoneVoices.engine(context).file.size, PhoneVoices.downloadSize(context, voice))
            for (lang in listOf("ru", "en", "de")) {
                val sample = PhoneVoices.sample(context, voice, lang)
                val spoken = if (lang == "ru" || voice == PhoneVoice.DMITRI) "ru" else "en"
                assertEquals("https://dl.vynkor.win/android/tts/samples/${voice.id}-$spoken-${sample.sha256.take(8)}.ogg", sample.url)
            }
        }
    }

    @Test
    fun `the language follows the letters`() {
        assertEquals("ru", SpokenLang.of("Встреча в 10:00, Zoom", "en"))
        assertEquals("uk", SpokenLang.of("Зустріч о десятій", "ru"))
        assertEquals("en", SpokenLang.of("A meeting at ten", "ru"))
        assertEquals("de", SpokenLang.of("Ein Treffen um zehn", "de"))
        assertEquals("ja", SpokenLang.of("会議は十時です", "ru"))
        assertEquals("ru", SpokenLang.of("10:00", "ru"))
        assertNull(SpokenLang.of("十点开会", "ru"))
    }

    @Test
    fun `what a voice cannot read is left to Android`() {
        assertEquals("ru", PhoneVoice.DMITRI.langOf("Привет", "ru"))
        assertNull(PhoneVoice.DMITRI.langOf("Hello", "ru"))
        assertEquals("en", PhoneVoice.ANNA.langOf("Hello", "ru"))
        assertNull(PhoneVoice.ANNA.langOf("你好", "ru"))
    }

    @Test
    fun `the first piece is short and nothing is lost`() {
        val text = "План на сегодня\n10:00 созвон\n14:30 стоматолог.\n***\n" + "Очень длинное предложение про погоду. ".repeat(20)
        val pieces = PhoneSpeaker.pieces(text)
        assertEquals(listOf("План на сегодня.", "10:00 созвон. 14:30 стоматолог."), pieces.take(2))
        assertTrue(pieces[2].length <= 100)
        assertTrue(pieces.all { it.length <= 200 && it.any(Char::isLetterOrDigit) })
        assertEquals(20, Regex("погоду").findAll(pieces.joinToString(" ")).count())
        assertEquals(emptyList<String>(), PhoneSpeaker.pieces("—\n"))
        assertEquals(listOf("Готово."), PhoneSpeaker.pieces("Готово"))
        assertEquals("Сегодня после обеда,", PhoneSpeaker.pieces("Сегодня после обеда, как и вчера, будет дождь, а вечером прояснится.").first())
        // later parts of the same answer grow the same way
        assertTrue(PhoneSpeaker.pieces("Очень длинное предложение про погоду. ".repeat(9), made = 1).first().length <= 60)
    }

    @Test
    fun `an archive cannot write outside its folder`() {
        fun zip(name: String): File = temp.newFile().also { file ->
            ZipOutputStream(file.outputStream()).use {
                it.putNextEntry(ZipEntry(name))
                it.write(1)
            }
        }
        val target = File(temp.root, "voice")
        PhoneVoices.unpack(zip("lang/ru"), target)
        assertEquals(1L, File(target, "lang/ru").length())
        assertThrows(IOException::class.java) { PhoneVoices.unpack(zip("../evil"), target) }
        assertFalse(File(temp.root, "evil").exists())
    }
}

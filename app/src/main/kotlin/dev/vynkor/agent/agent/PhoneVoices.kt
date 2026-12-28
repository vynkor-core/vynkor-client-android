package dev.vynkor.agent.agent

import android.content.Context
import android.os.Process
import android.util.Log
import androidx.annotation.StringRes
import dev.vynkor.agent.R
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Voices that run on the phone. Several share one download ([pack]) and differ by [speaker]. */
internal enum class PhoneVoice(
    val id: String,
    val pack: String,
    val speaker: Int,
    @StringRes val title: Int,
    @StringRes val about: Int,
) {
    ANNA("anna", PhoneVoices.SUPERTONIC, 0, R.string.voice_anna, R.string.voice_female),
    MARIA("maria", PhoneVoices.SUPERTONIC, 1, R.string.voice_maria, R.string.voice_female),
    MARK("mark", PhoneVoices.SUPERTONIC, 5, R.string.voice_mark, R.string.voice_male),
    LEO("leo", PhoneVoices.SUPERTONIC, 6, R.string.voice_leo, R.string.voice_male),
    DMITRI("dmitri", PhoneVoices.PIPER, 0, R.string.voice_dmitri, R.string.voice_male_russian);

    /** The language to read [text] in, or null when this voice cannot. */
    fun langOf(text: String, phoneLang: String): String? {
        val lang = SpokenLang.of(text, phoneLang)
        return if (pack == PhoneVoices.PIPER) lang.takeIf { it == "ru" } else lang?.takeIf { it in SUPERTONIC_LANGS }
    }

    companion object {
        fun byId(id: String?): PhoneVoice? = entries.firstOrNull { it.id == id }

        private val SUPERTONIC_LANGS = setOf(
            "en", "ko", "ja", "ar", "bg", "cs", "da", "de", "el", "es", "et", "fi", "fr", "hi", "hr", "hu",
            "id", "it", "lt", "lv", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "vi",
        )
    }
}

/** A guess by the letters, enough to pick how to read a text. */
internal object SpokenLang {
    private val CYRILLIC = setOf("ru", "uk", "bg", "be", "sr", "mk", "kk", "ky", "tg", "mn")
    private val OTHER = setOf("ja", "ko", "zh", "ar", "he", "fa", "hi", "el", "th", "ka", "hy")

    fun of(text: String, phoneLang: String): String? {
        val count = HashMap<Character.UnicodeScript, Int>()
        text.codePoints().filter(Character::isLetter).forEach { count.merge(Character.UnicodeScript.of(it), 1, Int::plus) }
        // Japanese mixes three scripts; one kana letter tells it from Chinese
        if (Character.UnicodeScript.HIRAGANA in count || Character.UnicodeScript.KATAKANA in count) return "ja"
        return when (count.maxByOrNull { it.value }?.key) {
            // nothing but numbers
            null -> phoneLang
            Character.UnicodeScript.CYRILLIC -> when {
                text.any { it in "іїєґІЇЄҐ" } -> "uk"
                phoneLang == "bg" -> "bg"
                else -> "ru"
            }
            Character.UnicodeScript.LATIN -> if (phoneLang in CYRILLIC || phoneLang in OTHER) "en" else phoneLang
            Character.UnicodeScript.HANGUL -> "ko"
            Character.UnicodeScript.ARABIC -> "ar"
            Character.UnicodeScript.DEVANAGARI -> "hi"
            Character.UnicodeScript.GREEK -> "el"
            else -> null
        }
    }
}

/** One archive with everything a voice needs. */
internal data class VoicePack(val id: String, val name: String, val file: RemoteFile, val unpacked: Long)

/** `assets/voices.json`, made by scripts/publish-tts-voices.sh: the packs, and short recordings to choose by. */
internal class VoiceCatalog(val packs: List<VoicePack>, val samples: Map<String, RemoteFile>) {
    companion object {
        fun parse(json: String): VoiceCatalog {
            fun list(root: JSONObject, key: String) = root.getJSONArray(key).let { a -> (0 until a.length()).map(a::getJSONObject) }
            fun file(o: JSONObject) = RemoteFile(o.getString("url"), o.getLong("size"), o.getString("sha256"))
            val root = JSONObject(json)
            return VoiceCatalog(
                list(root, "packs").map { VoicePack(it.getString("id"), it.getString("name"), file(it), it.getLong("unpacked")) },
                list(root, "samples").associate { it.getString("name") to file(it) },
            )
        }
    }
}

/** Downloads and keeps the voices. The download belongs to the process: leaving the screen does not stop it. */
internal object PhoneVoices {
    const val SUPERTONIC = "supertonic-3"
    const val PIPER = "piper-dmitri"
    private const val TAG = "PhoneVoices"
    private const val DIR = "tts"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<SpeechModel.State>(SpeechModel.State.Missing)
    val state: StateFlow<SpeechModel.State> = _state.asStateFlow()
    private var job: Job? = null
    private var loading: String? = null

    @Volatile
    private var known: VoiceCatalog? = null

    /** Too slow on 32-bit phones; their APK comes without the library. */
    val supported: Boolean get() = Process.is64Bit()

    private fun catalog(context: Context): VoiceCatalog = known ?: VoiceCatalog.parse(
        context.assets.open("voices.json").bufferedReader().use { it.readText() },
    ).also { known = it }

    fun pack(context: Context, voice: PhoneVoice): VoicePack = catalog(context).packs.first { it.name == voice.pack }

    /** How [voice] sounds: in Russian for [lang] "ru", else in English where it can. */
    fun sample(context: Context, voice: PhoneVoice, lang: String): RemoteFile {
        val samples = catalog(context).samples
        return samples["${voice.id}-$lang"] ?: samples["${voice.id}-en"] ?: samples.getValue("${voice.id}-ru")
    }

    /** Downloads the recording once; it stays in the cache. */
    suspend fun sampleFile(context: Context, voice: PhoneVoice, lang: String): File {
        val remote = sample(context, voice, lang)
        val file = File(File(context.cacheDir, "voice-samples"), remote.url.substringAfterLast('/'))
        if (file.length() != remote.size) Downloader.fetch(remote, file)
        return file
    }

    private fun root(context: Context) = File(context.filesDir, DIR)

    fun dir(context: Context, voice: PhoneVoice) = File(root(context), pack(context, voice).id)

    // the folder gets its name only when everything is in it
    fun installed(context: Context, voice: PhoneVoice): Boolean = dir(context, voice).isDirectory

    fun downloading(voice: PhoneVoice): Boolean = loading == voice.pack && _state.value is SpeechModel.State.Downloading

    @Synchronized
    fun download(context: Context, voice: PhoneVoice) {
        if (downloading(voice)) return
        job?.cancel()
        val app = context.applicationContext
        val pack = pack(app, voice)
        val target = dir(app, voice)
        loading = voice.pack
        _state.value = SpeechModel.State.Downloading(0)
        job = scope.launch {
            val archive = File(root(app), "${pack.id}.zip")
            try {
                Downloader.fetch(pack.file, archive) { if (isActive) _state.value = SpeechModel.State.Downloading(it) }
                if (root(app).usableSpace < pack.unpacked + SPARE) throw NoSpaceException(pack.unpacked + SPARE)
                val fresh = File(root(app), "${pack.id}.new")
                fresh.deleteRecursively()
                unpack(archive, fresh) { ensureActive() }
                archive.delete()
                target.deleteRecursively()
                if (!fresh.renameTo(target)) throw IOException("cannot move the voice")
                // an older edition of the same voice
                root(app).listFiles()?.filter { it.name.startsWith("${pack.name}-") && it != target }?.forEach { it.deleteRecursively() }
                if (isActive) _state.value = SpeechModel.State.Ready
            } catch (e: IOException) {
                Log.w(TAG, "voice download failed", e)
                if (isActive) _state.value = SpeechModel.State.Failed(e is NoSpaceException)
            }
        }
    }

    /** Stops the download; what has arrived is kept for the next try. */
    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
        loading = null
        _state.value = SpeechModel.State.Missing
    }

    fun delete(context: Context, voice: PhoneVoice) {
        if (loading == voice.pack) cancel()
        val dir = dir(context, voice)
        val old = File("${dir.path}.old")
        // gone for [installed] at once; the engine may still be reading the files
        dir.renameTo(old)
        PhoneVoiceEngine.unload { old.deleteRecursively() }
        _state.value = SpeechModel.State.Missing
    }

    internal fun unpack(archive: File, target: File, check: () -> Unit = {}) {
        val inside = target.canonicalPath + File.separator
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val file = File(target, entry.name)
                if (!file.canonicalPath.startsWith(inside)) throw IOException("bad path in archive")
                if (entry.isDirectory) continue
                file.parentFile?.mkdirs()
                file.outputStream().use { out ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        check()
                        val read = zip.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                }
            }
        }
    }

    private const val SPARE = 32L * 1024 * 1024
}

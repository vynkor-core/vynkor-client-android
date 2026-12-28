package dev.vynkor.agent.agent

import android.content.Context
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** One downloadable model and the languages it is offered for. */
internal data class SpeechPack(val id: String, val langs: List<String>, val file: RemoteFile) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("langs", JSONArray(langs))
        .put("url", file.url).put("size", file.size).put("sha256", file.sha256)
}

/**
 * The speech models on our server: `android/stt/v<ENGINE>/models.json`, made by
 * scripts/publish-stt-model.sh. New languages and better models appear without
 * an app update; the copy in the APK serves until the first answer.
 */
internal data class SpeechCatalog(val vad: RemoteFile, val packs: List<SpeechPack>) {

    val langs: List<String> get() = packs.flatMap { it.langs }.distinct()

    fun packFor(lang: String): SpeechPack? = packs.firstOrNull { lang in it.langs }

    /** The offered language closest to what the phone speaks. */
    fun langFor(locales: List<Locale>): String =
        locales.firstNotNullOfOrNull { locale ->
            val same = langs.filter { Locale.forLanguageTag(it).language == Locale.forLanguageTag(locale.toLanguageTag()).language }
            same.firstOrNull { Locale.forLanguageTag(it).script == locale.script } ?: same.firstOrNull()
        } ?: langs.firstOrNull { it == "en" } ?: langs.first()

    companion object {
        /** What `tinyasr_version` of the built-in library is; each version has its own list. */
        const val ENGINE = 10
        private const val HOST = "https://dl.vynkor.win/"
        const val URL = "${HOST}android/stt/v$ENGINE/models.json"
        private const val ASSET = "speech_models.json"
        private const val MAX_BYTES = 256 * 1024
        private val ID = Regex("[a-z0-9][a-z0-9.-]{0,63}")
        private val SHA = Regex("[0-9a-f]{64}")

        /** Throws [JSONException] when it is not a catalog this version can use. */
        fun parse(json: String): SpeechCatalog {
            val o = JSONObject(json)
            val packs = o.getJSONArray("packs")
            val usable = (0 until packs.length()).map { packs.getJSONObject(it) }
                .filter { it.optInt("engine", ENGINE) <= ENGINE }
                .map(::pack)
            if (usable.isEmpty()) throw JSONException("no usable packs")
            return SpeechCatalog(file(o.getJSONObject("vad")), usable)
        }

        fun pack(o: JSONObject): SpeechPack {
            val id = o.getString("id")
            // it becomes a directory name
            if (!ID.matches(id)) throw JSONException("bad pack id")
            val langs = o.getJSONArray("langs").let { a -> (0 until a.length()).map(a::getString) }
            if (langs.isEmpty()) throw JSONException("pack without languages")
            return SpeechPack(id, langs, file(o))
        }

        private fun file(o: JSONObject): RemoteFile {
            val file = RemoteFile(o.getString("url"), o.getLong("size"), o.getString("sha256"))
            if (!file.url.startsWith(HOST) || file.size <= 0 || !SHA.matches(file.sha256)) throw JSONException("bad file")
            return file
        }

        fun builtIn(context: Context): SpeechCatalog =
            parse(context.assets.open(ASSET).bufferedReader().use { it.readText() })

        /** The published catalog, checked; throws [IOException]. */
        suspend fun fetch(): Pair<SpeechCatalog, String> = withContext(Dispatchers.IO) {
            val json = Downloader.text(URL, MAX_BYTES)
            try {
                parse(json) to json
            } catch (e: JSONException) {
                throw IOException("bad catalog", e)
            }
        }
    }
}

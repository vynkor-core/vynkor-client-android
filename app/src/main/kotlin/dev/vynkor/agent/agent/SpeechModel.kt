package dev.vynkor.agent.agent

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject

/**
 * The on-device speech model of the chosen language. Not everyone dictates, so
 * it is downloaded when first needed instead of living in the APK. The
 * download belongs to the process: leaving the screen does not stop it.
 */
internal object SpeechModel {
    private const val TAG = "SpeechModel"
    private const val DIR = "stt"
    private const val MODEL = "model.tzf"
    private const val PACK = "pack.json"
    private const val VAD = "silero_vad.onnx"
    private const val CATALOG = "models.json"
    private const val CATALOG_AGE_MS = 24 * 60 * 60 * 1000L

    /** The Russian-only model of the versions up to 0.1.4, for a library that is gone. */
    private const val OLD = "zipformer-ru-int8"

    sealed interface State {
        data object Missing : State
        data class Downloading(val done: Long) : State
        data object Ready : State
        data class Failed(val noSpace: Boolean) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null
    private var refreshing: Job? = null

    @Volatile
    private var catalog: SpeechCatalog? = null

    private fun dir(context: Context) = File(context.filesDir, DIR)

    fun catalog(context: Context): SpeechCatalog = catalog ?: load(context).also { catalog = it }

    private fun load(context: Context): SpeechCatalog = try {
        SpeechCatalog.parse(File(dir(context), CATALOG).readText())
    } catch (_: IOException) {
        SpeechCatalog.builtIn(context)
    } catch (_: JSONException) {
        SpeechCatalog.builtIn(context)
    }

    /** Asks the server for the list once a day. Without an answer the known one stays. */
    fun refreshCatalog(context: Context) {
        val app = context.applicationContext
        val saved = File(dir(app), CATALOG)
        if (System.currentTimeMillis() - saved.lastModified() in 0 until CATALOG_AGE_MS) return
        if (refreshing?.isActive == true) return
        refreshing = scope.launch {
            try {
                val (fresh, json) = SpeechCatalog.fetch()
                saved.parentFile?.mkdirs()
                val part = File(saved.path + ".part")
                part.writeText(json)
                if (part.renameTo(saved)) catalog = fresh
            } catch (e: IOException) {
                Log.w(TAG, "model list not refreshed", e)
            }
        }
    }

    fun lang(context: Context): String {
        val known = catalog(context)
        val chosen = AppPrefs.speechLang(context)
        if (chosen != null && pack(context, chosen) != null) return chosen
        val locales = context.resources.configuration.locales
        return known.langFor((0 until locales.size()).map { locales[it] })
    }

    /** Takes effect with the next recording. A running download of another model stops. */
    fun setLang(context: Context, lang: String) {
        val before = pack(context)?.id
        AppPrefs.setSpeechLang(context, lang)
        if (pack(context)?.id != before) cancel()
    }

    fun pack(context: Context): SpeechPack? = pack(context, lang(context))

    /** What the server offers; but a model already on the phone is not asked to be replaced by a newer one. */
    private fun pack(context: Context, lang: String): SpeechPack? {
        val offered = catalog(context).packFor(lang)
        if (offered != null && complete(context, offered)) return offered
        return installedPacks(context).firstOrNull { lang in it.langs } ?: offered
    }

    private fun installedPacks(context: Context): List<SpeechPack> =
        dir(context).listFiles().orEmpty().filter { it.isDirectory }.mapNotNull {
            try {
                SpeechCatalog.pack(JSONObject(File(it, PACK).readText()))
            } catch (_: IOException) {
                null
            } catch (_: JSONException) {
                null
            }
        }.filter { complete(context, it) }

    fun file(context: Context, pack: SpeechPack) = File(File(dir(context), pack.id), MODEL)
    fun vadFile(context: Context) = File(dir(context), VAD)

    // files get their final name only after the checksum matched, so the size is enough here
    private fun complete(context: Context, pack: SpeechPack) = file(context, pack).length() == pack.file.size

    fun installed(context: Context): Boolean = isOnPhone(context, lang(context))

    fun isOnPhone(context: Context, lang: String): Boolean =
        vadFile(context).exists() && pack(context, lang)?.let { complete(context, it) } == true

    fun totalBytes(context: Context): Long = (pack(context)?.file?.size ?: 0) + catalog(context).vad.size

    @Synchronized
    fun download(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        val pack = pack(app) ?: return
        val vad = catalog(app).vad
        _state.value = State.Downloading(0)
        job = scope.launch {
            try {
                var before = 0L
                for ((remote, target) in listOf(vad to vadFile(app), pack.file to file(app, pack))) {
                    if (target.length() != remote.size) {
                        Downloader.fetch(remote, target) { if (isActive) _state.value = State.Downloading(before + it) }
                    }
                    before += remote.size
                    if (isActive) _state.value = State.Downloading(before)
                }
                File(file(app, pack).parentFile, PACK).writeText(pack.toJson().toString())
                File(dir(app), OLD).deleteRecursively()
                if (isActive) _state.value = State.Ready
            } catch (e: IOException) {
                Log.w(TAG, "model download failed", e)
                if (isActive) _state.value = State.Failed(e is NoSpaceException)
            }
        }
    }

    /** Stops the download; what has arrived is kept for the next try. */
    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
        _state.value = State.Missing
    }

    /** Deletes the model of the chosen language. */
    @Synchronized
    fun delete(context: Context) {
        cancel()
        SttEngine.get(context).unload()
        pack(context)?.let { file(context, it).parentFile?.deleteRecursively() }
        _state.value = State.Missing
    }

    /** 73 MB nobody can use any more. */
    fun dropOld(context: Context) {
        val old = File(dir(context), OLD)
        if (old.exists()) scope.launch { old.deleteRecursively() }
    }
}

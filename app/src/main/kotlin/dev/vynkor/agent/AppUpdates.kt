package dev.vynkor.agent

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import dev.vynkor.agent.agent.AppPrefs
import dev.vynkor.agent.agent.AppRelease
import dev.vynkor.agent.agent.Downloader
import dev.vynkor.agent.agent.NoSpaceException
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The app is not in a store, so it looks for its own updates: asks
 * dl.vynkor.win twice a day while in use, downloads the APK on an unmetered
 * network and installs it when the user says so. Nothing about the phone is
 * sent. Android itself refuses an APK signed with another key.
 */
internal object AppUpdates {
    sealed interface State {
        data object Unknown : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: AppRelease) : State
        data class Downloading(val release: AppRelease, val done: Long) : State
        data class Ready(val release: AppRelease) : State
        data class Installing(val release: AppRelease) : State
        data class Failed(val reason: Reason, val release: AppRelease?) : State
    }

    enum class Reason { NETWORK, NO_SPACE, BAD_FILE, INSTALL }

    private const val TAG = "AppUpdates"
    private const val PREFS = "app_updates"
    private const val KEY_CHECKED = "checked_at"
    private const val KEY_MANIFEST = "manifest"
    private const val KEY_INSTALLING = "installing"
    private const val CHECK_EVERY_MS = 12L * 60 * 60 * 1000
    private const val MAX_MANIFEST_CHARS = 64 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Unknown)
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null

    /** The version put off with "Later", until the app starts again. */
    var postponed = 0L

    /** Debug builds have another key and could not install a release. */
    val supported: Boolean get() = BuildConfig.UPDATE_URL.isNotEmpty()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun dir(context: Context) = File(context.cacheDir, "updates")
    private fun apk(context: Context, release: AppRelease) = File(dir(context), "vynkor-orb-${release.versionCode}.apk")

    /** On every visit to Home: cheap unless the last look was long ago. */
    fun onAppOpen(context: Context) {
        if (!supported || !AppPrefs.autoUpdate(context)) return
        val since = System.currentTimeMillis() - prefs(context).getLong(KEY_CHECKED, 0)
        // a clock moved back must not stop the checks
        val stale = since !in 0 until CHECK_EVERY_MS
        if (!stale && _state.value !is State.Unknown && _state.value !is State.Available) return
        run(context) { look(it, fetch = stale, download = unmetered(it)) }
    }

    /** Asked by the user: look now and download over any network. */
    fun checkNow(context: Context) = run(context) { look(it, fetch = true, download = true) }

    fun download(context: Context, release: AppRelease) = run(context) { get(it, release) }

    @Synchronized
    private fun run(context: Context, work: suspend (Context) -> Unit) {
        if (!supported || job?.isActive == true || _state.value is State.Installing) return
        val app = context.applicationContext
        job = scope.launch { work(app) }
    }

    private suspend fun look(context: Context, fetch: Boolean, download: Boolean) {
        if (fetch) {
            _state.value = State.Checking
            try {
                val manifest = readManifest()
                prefs(context).edit { putString(KEY_MANIFEST, manifest).putLong(KEY_CHECKED, System.currentTimeMillis()) }
            } catch (e: IOException) {
                Log.w(TAG, "update check failed", e)
                _state.value = State.Failed(Reason.NETWORK, null)
                return
            }
        }
        val release = prefs(context).getString(KEY_MANIFEST, null)
            ?.let { AppRelease.parse(it, Build.SUPPORTED_ABIS.toList(), BuildConfig.UPDATE_URL.substringBeforeLast('/')) }
        val newer = release?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
        dir(context).listFiles()?.filter { newer == null || !it.name.startsWith(apk(context, newer).name) }?.forEach { it.delete() }
        when {
            newer == null -> _state.value = State.UpToDate
            download || apk(context, newer).exists() -> get(context, newer)
            else -> _state.value = State.Available(newer)
        }
    }

    private suspend fun get(context: Context, release: AppRelease) {
        val file = apk(context, release)
        try {
            if (file.length() != release.apk.size) {
                _state.value = State.Downloading(release, Downloader.partOf(file).length())
                Downloader.fetch(release.apk, file) { _state.value = State.Downloading(release, it) }
            }
            if (trusted(context, file, release)) {
                _state.value = State.Ready(release)
            } else {
                file.delete()
                _state.value = State.Failed(Reason.BAD_FILE, release)
            }
        } catch (e: IOException) {
            Log.w(TAG, "update download failed", e)
            _state.value = State.Failed(if (e is NoSpaceException) Reason.NO_SPACE else Reason.NETWORK, release)
        }
    }

    private fun readManifest(): String {
        val conn = URL(BuildConfig.UPDATE_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", "VynkorOrb")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(MAX_MANIFEST_CHARS)
                var length = 0
                while (length < buffer.size) {
                    val read = reader.read(buffer, length, buffer.size - length)
                    if (read < 0) break
                    length += read
                }
                String(buffer, 0, length)
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun unmetered(context: Context): Boolean =
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false

    // ------------------------------------------------------------ installing

    /** The same app, the promised version, the same key. */
    private fun trusted(context: Context, file: File, release: AppRelease): Boolean {
        val pm = context.packageManager
        val offered = pm.getPackageArchiveInfo(file.path, signatureFlags()) ?: return false
        if (offered.packageName != context.packageName || code(offered) != release.versionCode) return false
        val theirs = signers(offered)
        // some versions cannot read signers of a file; the system checks them again when installing
        return theirs.isEmpty() || theirs == signers(pm.getPackageInfo(context.packageName, signatureFlags()))
    }

    @Suppress("DEPRECATION")
    private fun signatureFlags() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val found = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.signingInfo?.apkContentsSigners else info.signatures
        return found.orEmpty().map { it.toCharsString() }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun code(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()

    /** False when Android first wants the user to allow installs from this app. */
    fun mayInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun install(context: Context, release: AppRelease) = run(context) { app ->
        _state.value = State.Installing(release)
        try {
            val installer = app.packageManager.packageInstaller
            // sessions of tries that went nowhere keep their copy of the APK
            installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
            val file = apk(app, release)
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(app.packageName)
                setSize(file.length())
                // after the first update made by the app itself Android stops asking
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                prefs(app).edit(commit = true) { putBoolean(KEY_INSTALLING, true) }
                session.commit(statusIntent(app, id).intentSender)
            }
        } catch (e: Exception) {
            Log.w(TAG, "install failed", e)
            onInstallEnded(app, cancelled = false)
        }
    }

    private fun statusIntent(context: Context, id: Int): PendingIntent {
        // the system adds the outcome to the intent, so it has to be mutable
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val intent = Intent(context, UpdateReceiver::class.java).setAction(UpdateReceiver.ACTION_STATUS)
        return PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
    }

    fun onInstallEnded(context: Context, cancelled: Boolean) {
        prefs(context).edit { remove(KEY_INSTALLING) }
        val release = (_state.value as? State.Installing)?.release ?: return
        _state.value = if (cancelled) State.Ready(release) else State.Failed(Reason.INSTALL, release)
    }

    /** True once, right after an update made from inside the app. */
    fun takeInstalled(context: Context): Boolean {
        val ours = prefs(context).getBoolean(KEY_INSTALLING, false)
        prefs(context).edit { remove(KEY_INSTALLING) }
        dir(context).deleteRecursively()
        return ours
    }
}

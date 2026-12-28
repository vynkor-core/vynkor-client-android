package dev.vynkor.agent

import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.PhoneVoice
import dev.vynkor.agent.agent.PhoneVoices
import dev.vynkor.agent.agent.SpeechModel
import dev.vynkor.agent.agent.SpeechModel.State
import dev.vynkor.agent.databinding.DialogDownloadBinding
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** "Русский", "Узбекский (латиница)": the language as the app's own language calls it. */
internal fun Context.speechLangName(lang: String): String {
    val own = resources.configuration.locales[0]
    return Locale.forLanguageTag(lang).getDisplayName(own).replaceFirstChar { it.titlecase(own) }
}

/** What the download windows need to know about a download. */
private class Download(
    @StringRes val title: Int,
    @StringRes val failed: Int,
    val bytes: Long,
    val state: StateFlow<State>,
    val start: () -> Unit,
    val cancel: () -> Unit,
)

/** Offers the on-device speech model when it is missing. True once it is on the phone. */
internal suspend fun AppCompatActivity.ensureSpeechModel(): Boolean {
    if (SpeechModel.installed(this)) return true
    SpeechModel.refreshCatalog(this)
    val download = Download(
        R.string.speech_model_downloading, R.string.speech_model_failed, SpeechModel.totalBytes(this),
        SpeechModel.state, { SpeechModel.download(this) }, SpeechModel::cancel,
    )
    // already on its way: show how far, do not ask again
    if (SpeechModel.state.value !is State.Downloading) {
        if (!askForSpeechModel()) return false
        download.start()
    }
    return follow(download)
}

/** The same for a voice to read aloud with. */
internal suspend fun AppCompatActivity.ensureVoice(voice: PhoneVoice): Boolean {
    if (PhoneVoices.installed(this, voice)) return true
    val bytes = PhoneVoices.pack(this, voice).file.size
    if (!PhoneVoices.downloading(voice)) {
        if (!askForVoice(voice, bytes)) return false
        PhoneVoices.download(this, voice)
    }
    return follow(Download(
        R.string.voice_downloading, R.string.voice_download_failed, bytes,
        PhoneVoices.state, { PhoneVoices.download(this, voice) }, PhoneVoices::cancel,
    ))
}

private suspend fun AppCompatActivity.follow(download: Download): Boolean {
    while (true) {
        when (val end = showProgress(download)) {
            is State.Ready -> return true
            is State.Failed -> if (retry(download, end)) download.start() else return false
            else -> return false
        }
    }
}

private suspend fun AppCompatActivity.askForVoice(voice: PhoneVoice, bytes: Long): Boolean = suspendCancellableCoroutine { waiting ->
    val shared = PhoneVoice.entries.filter { it.pack == voice.pack }
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.voice_download_title)
        .setMessage(getString(
            R.string.voice_download_body, shared.joinToString { getString(it.title) }, Formatter.formatShortFileSize(this, bytes),
        ))
        .setPositiveButton(R.string.download) { _, _ -> waiting.resume(true) }
        .setNegativeButton(R.string.not_now) { _, _ -> waiting.resume(false) }
        .setNeutralButton(R.string.voice_terms) { _, _ ->
            openLink(VOICE_TERMS)
            waiting.resume(false)
        }
        .setOnCancelListener { waiting.resume(false) }
        .show()
    waiting.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
}

private const val VOICE_TERMS = "https://dl.vynkor.win/android/tts/LICENSES.txt"

private suspend fun AppCompatActivity.askForSpeechModel(): Boolean = suspendCancellableCoroutine { waiting ->
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.speech_model_title)
        .setMessage(getString(
            R.string.speech_model_body,
            speechLangName(SpeechModel.lang(this)),
            Formatter.formatShortFileSize(this, SpeechModel.totalBytes(this)),
        ))
        .setPositiveButton(R.string.download) { _, _ -> waiting.resume(true) }
        .setNegativeButton(R.string.not_now) { _, _ -> waiting.resume(false) }
        .setOnCancelListener { waiting.resume(false) }
        .apply {
            // that screen is where providers are chosen
            if (this@askForSpeechModel is VoiceSettingsActivity) return@apply
            setNeutralButton(R.string.speech_model_provider) { _, _ ->
                startActivity(Intent(this@askForSpeechModel, VoiceSettingsActivity::class.java))
                waiting.resume(false)
            }
        }
        .show()
    waiting.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
}

private suspend fun AppCompatActivity.retry(download: Download, failure: State.Failed): Boolean =
    suspendCancellableCoroutine { waiting ->
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(download.failed)
            .setMessage(if (failure.noSpace) R.string.download_no_space else R.string.download_failed)
            .setPositiveButton(R.string.retry) { _, _ -> waiting.resume(true) }
            .setNegativeButton(R.string.not_now) { _, _ -> waiting.resume(false) }
            .setOnCancelListener { waiting.resume(false) }
            .show()
        waiting.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
    }

/** Null when the user closed the window; "Hide" leaves the download running. */
private suspend fun AppCompatActivity.showProgress(download: Download): State? = coroutineScope {
    val view = DialogDownloadBinding.inflate(layoutInflater)
    val end = CompletableDeferred<State?>()
    val dialog = MaterialAlertDialogBuilder(this@showProgress)
        .setTitle(download.title)
        .setView(view.root)
        .setPositiveButton(R.string.download_hide) { _, _ -> end.complete(null) }
        .setNegativeButton(R.string.cancel) { _, _ ->
            download.cancel()
            end.complete(null)
        }
        .setOnCancelListener { end.complete(null) }
        .show()
    val total = Formatter.formatShortFileSize(this@showProgress, download.bytes)
    val watching = launch {
        val last = download.state.onEach {
            if (it !is State.Downloading) return@onEach
            view.progress.setProgressCompat((it.done * 100 / download.bytes).toInt(), true)
            view.progressText.text = getString(
                R.string.download_progress_fmt,
                Formatter.formatShortFileSize(this@showProgress, it.done), total,
            )
        }.first { it !is State.Downloading }
        end.complete(last)
    }
    try {
        end.await()
    } finally {
        watching.cancel()
        dialog.dismiss()
    }
}

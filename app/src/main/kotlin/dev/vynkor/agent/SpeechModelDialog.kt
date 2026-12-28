package dev.vynkor.agent

import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.agent.SpeechModel
import dev.vynkor.agent.agent.SpeechModel.State
import dev.vynkor.agent.databinding.DialogDownloadBinding
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** "Русский", "Узбекский (латиница)": the language as the app's own language calls it. */
internal fun Context.speechLangName(lang: String): String {
    val own = resources.configuration.locales[0]
    return Locale.forLanguageTag(lang).getDisplayName(own).replaceFirstChar { it.titlecase(own) }
}

/** Offers the on-device speech model when it is missing. True once it is on the phone. */
internal suspend fun AppCompatActivity.ensureSpeechModel(): Boolean {
    if (SpeechModel.installed(this)) return true
    SpeechModel.refreshCatalog(this)
    // already on its way: show how far, do not ask again
    if (SpeechModel.state.value !is State.Downloading) {
        if (!askForSpeechModel()) return false
        SpeechModel.download(this)
    }
    while (true) {
        when (val end = showSpeechModelProgress()) {
            is State.Ready -> return true
            is State.Failed -> if (retrySpeechModel(end)) SpeechModel.download(this) else return false
            else -> return false
        }
    }
}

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

private suspend fun AppCompatActivity.retrySpeechModel(failure: State.Failed): Boolean =
    suspendCancellableCoroutine { waiting ->
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.speech_model_failed)
            .setMessage(if (failure.noSpace) R.string.download_no_space else R.string.download_failed)
            .setPositiveButton(R.string.retry) { _, _ -> waiting.resume(true) }
            .setNegativeButton(R.string.not_now) { _, _ -> waiting.resume(false) }
            .setOnCancelListener { waiting.resume(false) }
            .show()
        waiting.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
    }

/** Null when the user closed the window; "Hide" leaves the download running. */
private suspend fun AppCompatActivity.showSpeechModelProgress(): State? = coroutineScope {
    val view = DialogDownloadBinding.inflate(layoutInflater)
    val end = CompletableDeferred<State?>()
    val dialog = MaterialAlertDialogBuilder(this@showSpeechModelProgress)
        .setTitle(R.string.speech_model_downloading)
        .setView(view.root)
        .setPositiveButton(R.string.download_hide) { _, _ -> end.complete(null) }
        .setNegativeButton(R.string.cancel) { _, _ ->
            SpeechModel.cancel()
            end.complete(null)
        }
        .setOnCancelListener { end.complete(null) }
        .show()
    val bytes = SpeechModel.totalBytes(this@showSpeechModelProgress)
    val total = Formatter.formatShortFileSize(this@showSpeechModelProgress, bytes)
    val watching = launch {
        val last = SpeechModel.state.onEach {
            if (it !is State.Downloading) return@onEach
            view.progress.setProgressCompat((it.done * 100 / bytes).toInt(), true)
            view.progressText.text = getString(
                R.string.download_progress_fmt,
                Formatter.formatShortFileSize(this@showSpeechModelProgress, it.done), total,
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

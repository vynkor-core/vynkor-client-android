package dev.vynkor.agent

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.vynkor.agent.AppUpdates.Reason
import dev.vynkor.agent.AppUpdates.State
import dev.vynkor.agent.agent.AppRelease

internal fun AppCompatActivity.updateText(state: State): String {
    fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)
    return when (state) {
        State.Unknown -> getString(R.string.update_check)
        State.Checking -> getString(R.string.update_checking)
        State.UpToDate -> getString(R.string.update_latest)
        is State.Available -> getString(R.string.update_available_fmt, state.release.versionName, size(state.release.apk.size))
        is State.Downloading -> getString(
            R.string.update_downloading_fmt, state.release.versionName, size(state.done), size(state.release.apk.size),
        )
        is State.Ready -> getString(R.string.update_ready_fmt, state.release.versionName)
        is State.Installing -> getString(R.string.update_installing)
        is State.Failed -> getString(
            when (state.reason) {
                Reason.NETWORK -> R.string.update_failed_network
                Reason.NO_SPACE -> R.string.update_failed_space
                Reason.BAD_FILE -> R.string.update_failed_file
                Reason.INSTALL -> R.string.update_failed_install
            },
        )
    }
}

/** The next step from wherever the update is now. */
internal fun AppCompatActivity.onUpdateTap() {
    when (val state = AppUpdates.state.value) {
        is State.Ready -> installUpdate(state.release)
        is State.Available -> AppUpdates.download(this, state.release)
        is State.Checking, is State.Downloading, is State.Installing -> Unit
        is State.Failed -> {
            val release = state.release
            if (state.reason == Reason.INSTALL && release != null) installUpdate(release) else AppUpdates.checkNow(this)
        }
        State.Unknown, State.UpToDate -> AppUpdates.checkNow(this)
    }
}

internal fun AppCompatActivity.installUpdate(release: AppRelease) {
    if (AppUpdates.mayInstall(this)) {
        AppUpdates.install(this, release)
        return
    }
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.update_allow_title)
        .setMessage(R.string.update_allow_body)
        .setPositiveButton(R.string.update_allow_open) { _, _ ->
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            } catch (_: ActivityNotFoundException) {
                startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
            }
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}

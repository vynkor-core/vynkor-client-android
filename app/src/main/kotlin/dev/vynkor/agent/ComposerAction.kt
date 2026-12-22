package dev.vynkor.agent

import android.content.res.ColorStateList
import android.view.View
import androidx.annotation.AttrRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors

/** What the composer's single action button does right now: send swaps with mic in one slot. */
internal enum class ComposerAction(
    @DrawableRes val icon: Int,
    @StringRes val label: Int,
) {
    RECOGNIZING(R.drawable.ic_mic, R.string.voice_recognizing),
    RECORDING(R.drawable.ic_stop, R.string.voice_stop),
    STOP(R.drawable.ic_stop, R.string.stop_button),
    SEND(R.drawable.ic_send, R.string.send_button),
    MIC(R.drawable.ic_mic, R.string.mic_button),
    ;

    fun render(button: MaterialButton) {
        button.isEnabled = this != RECOGNIZING
        button.setIconResource(icon)
        button.contentDescription = button.context.getString(label)
        when (this) {
            RECOGNIZING, RECORDING -> {
                button.setIconTintResource(R.color.on_primary_container)
                button.backgroundTintList = button.themed(com.google.android.material.R.attr.colorPrimaryContainer)
            }
            STOP -> {
                button.setIconTintResource(R.color.on_error)
                button.backgroundTintList = button.themed(androidx.appcompat.R.attr.colorError)
            }
            SEND -> {
                button.iconTint = button.themed(com.google.android.material.R.attr.colorOnPrimary)
                button.backgroundTintList = button.themed(androidx.appcompat.R.attr.colorPrimary)
            }
            MIC -> {
                button.iconTint = button.themed(com.google.android.material.R.attr.colorOnSecondaryContainer)
                button.backgroundTintList = button.themed(com.google.android.material.R.attr.colorSecondaryContainer)
            }
        }
    }

    private fun View.themed(@AttrRes attr: Int): ColorStateList =
        ColorStateList.valueOf(MaterialColors.getColor(this, attr))
}

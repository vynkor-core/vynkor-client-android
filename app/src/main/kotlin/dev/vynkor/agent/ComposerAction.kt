package dev.vynkor.agent

import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.view.View
import androidx.annotation.AttrRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.content.res.AppCompatResources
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
        val before = button.getTag(R.id.composerAction) as? ComposerAction
        // rendered on every typed letter
        if (before == this) return
        button.setTag(R.id.composerAction, this)
        button.isEnabled = this != RECOGNIZING
        val background = button.backgroundTintList?.defaultColor
        setIcon(button, morph = before != null && before.icon != icon)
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
        if (before != null && background != null) fade(button, background)
    }

    private fun setIcon(button: MaterialButton, morph: Boolean) {
        val next = AppCompatResources.getDrawable(button.context, icon)?.mutate() ?: return
        val old = button.icon?.let { (it as? IconMorphDrawable)?.to ?: it }
        button.icon = if (morph && old != null && button.isLaidOut && ValueAnimator.areAnimatorsEnabled()) {
            IconMorphDrawable(old, next)
        } else {
            next
        }
    }

    /** The colour set above comes gradually. */
    private fun fade(button: MaterialButton, from: Int) {
        val to = button.backgroundTintList?.defaultColor ?: return
        if (to == from) return
        ValueAnimator.ofArgb(from, to).setDuration(220).apply {
            addUpdateListener {
                // another state may have come meanwhile
                if (button.getTag(R.id.composerAction) == this@ComposerAction) {
                    button.backgroundTintList = ColorStateList.valueOf(it.animatedValue as Int)
                }
            }
        }.start()
    }

    private fun View.themed(@AttrRes attr: Int): ColorStateList =
        ColorStateList.valueOf(MaterialColors.getColor(this, attr))
}

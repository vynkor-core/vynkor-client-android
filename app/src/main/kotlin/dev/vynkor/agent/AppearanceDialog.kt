package dev.vynkor.agent

import android.view.ContextThemeWrapper
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.radiobutton.MaterialRadioButton
import dev.vynkor.agent.agent.AppPrefs
import kotlin.math.roundToInt

private fun accentColor(accent: String): Int? = when (accent) {
    AppPrefs.ACCENT_VYNKOR -> R.color.primary
    AppPrefs.ACCENT_BLUE -> R.color.acc_blue_primary
    AppPrefs.ACCENT_GREEN -> R.color.acc_green_primary
    AppPrefs.ACCENT_PURPLE -> R.color.acc_purple_primary
    AppPrefs.ACCENT_ORANGE -> R.color.acc_orange_primary
    AppPrefs.ACCENT_ROSE -> R.color.acc_rose_primary
    else -> null
}

internal fun AppCompatActivity.showAppearanceDialog() {
    fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    val choices = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(dp(24), dp(12), dp(24), dp(12))
    }
    fun addHeading(label: Int) {
        choices.addView(TextView(this).apply {
            setText(label)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
            ViewCompat.setAccessibilityHeading(this, true)
        })
    }

    addHeading(R.string.appearance_theme_section)
    choices.addView(RadioGroup(this).apply {
        mapOf(
            AppPrefs.THEME_SYSTEM to R.string.theme_system,
            AppPrefs.THEME_LIGHT to R.string.theme_light,
            AppPrefs.THEME_DARK to R.string.theme_dark,
        ).forEach { (value, label) ->
            val option = MaterialRadioButton(this@showAppearanceDialog).apply {
                id = View.generateViewId()
                setText(label)
                minHeight = dp(48)
                setOnClickListener {
                    if (AppPrefs.theme(this@showAppearanceDialog) != value) {
                        AppPrefs.setTheme(this@showAppearanceDialog, value)
                        recreate()
                    }
                }
            }
            addView(option)
            if (AppPrefs.theme(this@showAppearanceDialog) == value) check(option.id)
        }
    })

    addHeading(R.string.appearance_accent_section)
    val accents = buildList {
        add(AppPrefs.ACCENT_VYNKOR to R.string.accent_vynkor)
        if (AppPrefs.supportsWallpaperAccent()) add(AppPrefs.ACCENT_WALLPAPER to R.string.accent_wallpaper)
        add(AppPrefs.ACCENT_BLUE to R.string.accent_blue)
        add(AppPrefs.ACCENT_GREEN to R.string.accent_green)
        add(AppPrefs.ACCENT_PURPLE to R.string.accent_purple)
        add(AppPrefs.ACCENT_ORANGE to R.string.accent_orange)
        add(AppPrefs.ACCENT_ROSE to R.string.accent_rose)
    }
    choices.addView(ChipGroup(this).apply {
        setSingleSelection(true)
        isSelectionRequired = true
        chipSpacingHorizontal = dp(8)
        accents.forEach { (value, label) ->
            val option = Chip(ContextThemeWrapper(
                this@showAppearanceDialog,
                com.google.android.material.R.style.Widget_Material3_Chip_Filter,
            )).apply {
                id = View.generateViewId()
                setText(label)
                isCheckable = true
                // the wallpaper accent has no single colour to show
                accentColor(value)?.let {
                    setChipIconResource(R.drawable.widget_dot)
                    chipIconTint = ContextCompat.getColorStateList(context, it)
                    chipIconSize = dp(16).toFloat()
                    isChipIconVisible = true
                }
                setOnClickListener {
                    if (AppPrefs.accent(this@showAppearanceDialog) != value) {
                        AppPrefs.setAccent(this@showAppearanceDialog, value)
                        recreate()
                    }
                }
            }
            addView(option)
            if (AppPrefs.accent(this@showAppearanceDialog) == value) check(option.id)
        }
    })

    val scroll = ScrollView(this).apply { addView(choices) }
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.appearance_title)
        .setView(scroll)
        .setPositiveButton(android.R.string.ok, null)
        .show()
}

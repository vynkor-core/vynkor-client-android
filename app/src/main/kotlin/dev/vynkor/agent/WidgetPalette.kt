package dev.vynkor.agent

import android.content.Context
import android.os.Build
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.IdRes
import androidx.core.content.ContextCompat
import dev.vynkor.agent.agent.AppPrefs

/** Colours of the chosen accent (Appearance -> Accent), as resources: RemoteViews has no theme. */
internal class WidgetPalette(
    @param:ColorRes val primary: Int,
    @param:ColorRes val onPrimary: Int,
    @param:ColorRes val container: Int,
    @param:ColorRes val onContainer: Int,
) {
    companion object {
        fun of(context: Context): WidgetPalette = when (AppPrefs.accent(context)) {
            AppPrefs.ACCENT_WALLPAPER -> WidgetPalette(
                R.color.wallpaper_primary, R.color.wallpaper_on_primary,
                R.color.wallpaper_primary_container, R.color.wallpaper_on_primary_container,
            )
            AppPrefs.ACCENT_BLUE -> WidgetPalette(
                R.color.acc_blue_primary, R.color.acc_blue_on_primary,
                R.color.acc_blue_primary_container, R.color.acc_blue_on_primary_container,
            )
            AppPrefs.ACCENT_GREEN -> WidgetPalette(
                R.color.acc_green_primary, R.color.on_primary,
                R.color.acc_green_container, R.color.acc_green_on_container,
            )
            AppPrefs.ACCENT_PURPLE -> WidgetPalette(
                R.color.acc_purple_primary, R.color.on_primary,
                R.color.acc_purple_container, R.color.acc_purple_on_container,
            )
            AppPrefs.ACCENT_ORANGE -> WidgetPalette(
                R.color.acc_orange_primary, R.color.on_primary,
                R.color.acc_orange_container, R.color.acc_orange_on_container,
            )
            AppPrefs.ACCENT_ROSE -> WidgetPalette(
                R.color.acc_rose_primary, R.color.on_primary,
                R.color.acc_rose_container, R.color.acc_rose_on_container,
            )
            else -> WidgetPalette(
                R.color.primary, R.color.on_primary,
                R.color.primary_container, R.color.on_primary_container,
            )
        }
    }
}

/** By resource where possible: a resolved colour goes stale when the system theme flips. */
private fun RemoteViews.color(context: Context, @IdRes view: Int, method: String, @ColorRes color: Int) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        setColor(view, method, color)
    } else {
        setInt(view, method, ContextCompat.getColor(context, color))
    }
}

internal fun RemoteViews.tint(context: Context, @IdRes image: Int, @ColorRes color: Int) =
    color(context, image, "setColorFilter", color)

internal fun RemoteViews.textColor(context: Context, @IdRes text: Int, @ColorRes color: Int) =
    color(context, text, "setTextColor", color)

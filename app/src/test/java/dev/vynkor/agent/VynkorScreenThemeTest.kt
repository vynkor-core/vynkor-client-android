package dev.vynkor.agent

import android.content.Context
import android.view.LayoutInflater
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.color.MaterialColors
import dev.vynkor.agent.agent.AppPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VynkorScreenThemeTest {
    @Test
    @Config(qualifiers = "w400dp-h820dp-notnight")
    fun supportingScreensInflateInLightTheme() {
        checkScreens(ContextThemeWrapper(context(), R.style.Theme_Vynkor))
    }

    @Test
    @Config(qualifiers = "w1000dp-h720dp-night")
    fun supportingScreensInflateWithWallpaperAccentsInDarkTheme() {
        val themed = ContextThemeWrapper(context(), R.style.Theme_Vynkor)
        themed.theme.applyStyle(R.style.Theme_Vynkor_AccentWallpaper, true)

        assertEquals(
            ContextCompat.getColor(themed, android.R.color.system_accent1_200),
            MaterialColors.getColor(themed, androidx.appcompat.R.attr.colorPrimary, 0),
        )
        checkScreens(themed)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun lightThemeUsesBerryTokens() {
        val themed = ContextThemeWrapper(context(), R.style.Theme_Vynkor)
        assertBerry(themed, androidx.appcompat.R.attr.colorPrimary, 0xFF8A4A68)
        assertBerry(themed, com.google.android.material.R.attr.colorPrimaryContainer, 0xFFFFD8E8)
        assertBerry(themed, com.google.android.material.R.attr.colorTertiaryContainer, 0xFFFFDBC8)
        assertBerry(themed, com.google.android.material.R.attr.colorSurface, 0xFFFFF8F9)
        assertBerry(themed, com.google.android.material.R.attr.colorSurfaceContainerLowest, 0xFFFFFFFF)
    }

    @Test
    @Config(qualifiers = "night")
    fun darkThemeUsesBerryTokens() {
        val themed = ContextThemeWrapper(context(), R.style.Theme_Vynkor)
        assertBerry(themed, androidx.appcompat.R.attr.colorPrimary, 0xFFFFB0CF)
        assertBerry(themed, com.google.android.material.R.attr.colorPrimaryContainer, 0xFF6F3352)
        assertBerry(themed, com.google.android.material.R.attr.colorTertiaryContainer, 0xFF653E25)
        assertBerry(themed, com.google.android.material.R.attr.colorSurface, 0xFF1E1518)
        assertBerry(themed, com.google.android.material.R.attr.colorSurfaceContainerLowest, 0xFF160E11)
    }

    private fun assertBerry(context: Context, attr: Int, expected: Long) {
        assertEquals(
            context.resources.getResourceEntryName(attr),
            expected.toInt(),
            MaterialColors.getColor(context, attr, 0),
        )
    }

    @Test
    @Config(sdk = [30])
    fun wallpaperPreferenceUsesVynkorPaletteOnOlderAndroid() {
        val app = context()
        AppPrefs.setAccent(app, AppPrefs.ACCENT_WALLPAPER)
        assertEquals(AppPrefs.ACCENT_VYNKOR, AppPrefs.accent(app))
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun checkScreens(context: Context) {
        val inflater = LayoutInflater.from(context)
        val layouts = listOf(
            R.layout.activity_about,
            R.layout.activity_account,
            R.layout.sheet_pair_guide,
            R.layout.activity_cap_permissions,
            R.layout.activity_chat,
            R.layout.activity_chat_settings,
            R.layout.activity_home,
            R.layout.activity_hosts,
            R.layout.activity_lock,
            R.layout.activity_main,
            R.layout.activity_notification_filter,
            R.layout.activity_profile,
            R.layout.activity_project_chats,
            R.layout.activity_project_files,
            R.layout.activity_security,
            R.layout.activity_setup,
        )
        for (layout in layouts) {
            assertNotNull(context.resources.getResourceEntryName(layout), inflater.inflate(layout, null))
        }
    }
}

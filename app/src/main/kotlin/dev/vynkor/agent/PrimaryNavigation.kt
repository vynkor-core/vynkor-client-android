package dev.vynkor.agent

import android.content.Intent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.google.android.material.bottomnavigation.BottomNavigationView

/** The same three destinations and inset handling on each top-level screen. */
internal fun AppCompatActivity.bindPrimaryNavigation(
    content: View,
    navigation: BottomNavigationView,
    current: Int,
    onReselect: () -> Unit = {},
) {
    navigation.selectedItemId = current
    navigation.setOnItemReselectedListener {
        if (AppLock.unlocked) onReselect()
    }
    navigation.setOnItemSelectedListener { item ->
        if (AppLock.unlocked) {
            val destination = when (item.itemId) {
                R.id.home_current -> Intent(this, HomeActivity::class.java)
                R.id.home_chats -> Intent(this, ChatActivity::class.java)
                    .putExtra(ChatActivity.EXTRA_SHOW_HISTORY, true)
                R.id.home_settings -> Intent(this, MainActivity::class.java)
                else -> return@setOnItemSelectedListener false
            }
            startActivity(destination.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        // This bar belongs to the current screen, including after system Back.
        false
    }

    ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
        )
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        navigation.isVisible = !insets.isVisible(WindowInsetsCompat.Type.ime())
        view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
        WindowInsetsCompat.CONSUMED
    }
}

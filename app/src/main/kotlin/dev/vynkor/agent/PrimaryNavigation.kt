package dev.vynkor.agent

import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.content.Intent
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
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
            // the windows swap at once; only the content moves, see TabMotion
            val still = ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
            startActivity(destination.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT), still)
        }
        // This bar belongs to the current screen, including after system Back.
        false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && current != R.id.home_current) {
        overrideActivityTransition(AppCompatActivity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
    }
    lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onResume(owner: LifecycleOwner) = TabMotion.arrive(navigation, current)
    })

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

/**
 * Tabs are separate windows, but must feel like one: the bar stands still, its
 * marker moves over, and the new screen slides in from the side it lies on.
 */
private object TabMotion {
    private val order = listOf(R.id.home_current, R.id.home_chats, R.id.home_settings)
    private var last = 0

    fun arrive(navigation: BottomNavigationView, current: Int) {
        val from = last
        last = current
        if (from == 0 || from == current || !ValueAnimator.areAnimatorsEnabled()) return
        val shift = SHIFT_DP * navigation.resources.displayMetrics.density *
            if (order.indexOf(current) > order.indexOf(from)) 1 else -1
        (navigation.parent as ViewGroup).children.filter { it !== navigation }.forEach { view ->
            view.animate().cancel()
            view.translationX = shift
            // not from zero: the first frame would be an empty screen, seen as a blink
            view.alpha = START_ALPHA
            view.animate().translationX(0f).alpha(1f)
                .setDuration(DURATION_MS)
                .setInterpolator(PathInterpolator(0.05f, 0.7f, 0.1f, 1f))
                .withLayer()
        }
        // checked, not selected: selecting would navigate
        navigation.menu.findItem(from).isChecked = true
        navigation.post { navigation.menu.findItem(current).isChecked = true }
    }

    private const val SHIFT_DP = 44f
    private const val START_ALPHA = 0.4f
    private const val DURATION_MS = 320L
}

package dev.vynkor.agent

import android.widget.LinearLayout
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.addCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import dev.vynkor.agent.databinding.ActivityChatBinding

/** Reuses one searchable history view in the compact and expanded layouts. */
internal class ChatHistoryPanel(
    private val binding: ActivityChatBinding,
    backDispatcher: OnBackPressedDispatcher,
) {
    private val resources = binding.root.resources
    val isSideBySide = resources.getBoolean(R.bool.chat_history_side_by_side)
    val isOpen: Boolean get() = binding.drawerPanel.isVisible

    private val back = backDispatcher.addCallback(enabled = false) { close() }

    init {
        val panel = binding.drawerPanel
        binding.drawer.removeView(panel)
        val width = if (isSideBySide) resources.getDimensionPixelSize(R.dimen.chat_history_width) else 0
        val params = LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.MATCH_PARENT)
        if (!isSideBySide) params.weight = 1f
        binding.chatContent.addView(panel, 0, params)
        panel.isVisible = isSideBySide
    }

    fun toggle() {
        if (isOpen) close() else open()
    }

    fun open() {
        if (isSideBySide || isOpen) return
        showCompactHistory(true)
    }

    fun close() {
        if (isSideBySide || !isOpen) return
        showCompactHistory(false)
    }

    private fun showCompactHistory(show: Boolean) {
        ViewCompat.getWindowInsetsController(binding.root)?.hide(WindowInsetsCompat.Type.ime())
        if (show) binding.input.clearFocus() else binding.drawerSearch.clearFocus()
        binding.drawerPanel.isVisible = show
        binding.conversationPane.isVisible = !show
        back.isEnabled = show
    }
}

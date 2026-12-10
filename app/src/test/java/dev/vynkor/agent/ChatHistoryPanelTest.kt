package dev.vynkor.agent

import android.view.LayoutInflater
import androidx.activity.OnBackPressedDispatcher
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import dev.vynkor.agent.databinding.ActivityChatBinding
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatHistoryPanelTest {
    private fun inflate(): ActivityChatBinding {
        val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext(), R.style.Theme_Vynkor)
        return ActivityChatBinding.inflate(LayoutInflater.from(context))
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp")
    fun compactHistoryReplacesConversationAndBackReturns() {
        val binding = inflate()
        val back = OnBackPressedDispatcher()
        val panel = ChatHistoryPanel(binding, back)

        assertFalse(panel.isSideBySide)
        assertSame(binding.chatContent, binding.drawerPanel.parent)
        assertFalse(panel.isOpen)
        panel.open()
        assertTrue(panel.isOpen)
        assertFalse(binding.conversationPane.visibility == android.view.View.VISIBLE)
        back.onBackPressed()
        assertFalse(panel.isOpen)
        assertTrue(binding.conversationPane.visibility == android.view.View.VISIBLE)
    }

    @Test
    @Config(qualifiers = "w900dp-h700dp")
    fun expandedHistoryStaysBesideConversation() {
        val binding = inflate()
        val panel = ChatHistoryPanel(binding, OnBackPressedDispatcher())

        assertTrue(panel.isSideBySide)
        assertSame(binding.chatContent, binding.drawerPanel.parent)
        assertSame(binding.drawerPanel, binding.chatContent.getChildAt(0))
        panel.open()
        panel.close()
        assertTrue(panel.isOpen)
        assertSame(binding.chatContent, binding.drawerPanel.parent)
    }
}

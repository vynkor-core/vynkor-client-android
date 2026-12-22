package dev.vynkor.agent

import android.view.View
import androidx.appcompat.app.AppCompatActivity
import dev.vynkor.agent.agent.ChatMessage

/** Reads chat messages aloud; [onFinished] fires when one was read to the end. */
internal class ChatSpeech(
    activity: AppCompatActivity,
    private val pill: View,
    private val adapter: ChatAdapter,
    private val onFinished: () -> Unit,
) {
    private var speaking: ChatMessage? = null
    private val player = SpeechPlayer(
        activity,
        onFinished = {
            clear()
            onFinished()
        },
        onFailed = { clear() },
    )

    /** Same message: stop. Another one: switch to it. */
    fun toggle(message: ChatMessage) {
        val same = speaking?.id == message.id
        stop()
        if (same || !player.speak(message.content)) return
        speaking = message
        pill.visibility = View.VISIBLE
        adapter.setSpeaking(message)
    }

    fun stop() {
        player.stop()
        clear()
    }

    private fun clear() {
        speaking = null
        pill.visibility = View.GONE
        adapter.setSpeaking(null)
    }

    fun shutdown() = player.shutdown()
}

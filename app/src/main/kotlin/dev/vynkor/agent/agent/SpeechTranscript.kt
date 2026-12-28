package dev.vynkor.agent.agent

import org.json.JSONArray

/**
 * The text of one recording, built from the recognizer's events: words that
 * are final, and the open sentence, which every new event replaces.
 */
internal class SpeechTranscript {
    private val committed = StringBuilder()
    private var open = ""

    fun apply(events: String) {
        val list = JSONArray(events)
        for (i in 0 until list.length()) {
            val event = list.getJSONObject(i)
            when (event.optString("type")) {
                "commit" -> {
                    append(committed, event.optJSONArray("words"))
                    open = ""
                }
                "replace" -> {
                    committed.setLength(0)
                    append(committed, event.optJSONArray("words"))
                    open = ""
                }
                "partial" -> {
                    // continues the committed text, so that it knows whether to start with a space
                    val text = StringBuilder(committed)
                    append(text, event.optJSONArray("open"))
                    append(text, event.optJSONArray("tail"))
                    open = text.substring(committed.length)
                }
            }
        }
    }

    override fun toString() = committed.toString() + open

    /** `join`: written without a space before it, as in Chinese. */
    private fun append(to: StringBuilder, words: JSONArray?) {
        for (i in 0 until (words?.length() ?: 0)) {
            val word = words!!.getJSONObject(i)
            if (to.isNotEmpty() && !word.optBoolean("join")) to.append(' ')
            to.append(word.optString("text"))
        }
    }
}

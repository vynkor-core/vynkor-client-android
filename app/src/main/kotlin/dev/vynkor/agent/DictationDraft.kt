package dev.vynkor.agent

/** Inserts dictation at the original cursor and stops replacing text after a manual edit. */
internal class DictationDraft(draft: String, selection: Int) {
    private val split = selection.coerceIn(0, draft.length)
    private val prefix = draft.substring(0, split)
    private val suffix = draft.substring(split)
    private var lastApplied = draft
    private var manuallyEdited = false

    data class Update(val text: String, val cursor: Int)

    fun update(current: String, transcript: String): Update? {
        if (current != lastApplied) manuallyEdited = true
        if (manuallyEdited || transcript.isBlank()) return null
        val before = prefix + if (prefix.isNotEmpty() && !prefix.last().isWhitespace()) " " else ""
        val after = if (suffix.isNotEmpty() && !suffix.first().isWhitespace()) " " + suffix else suffix
        val spoken = transcript.trim()
        lastApplied = before + spoken + after
        return Update(lastApplied, before.length + spoken.length)
    }
}

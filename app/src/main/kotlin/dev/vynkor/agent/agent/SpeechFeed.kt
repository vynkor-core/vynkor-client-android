package dev.vynkor.agent.agent

/**
 * Takes an answer that is still being written and gives out what can already be read aloud: whole
 * sentences and lines, never half of a code block, a link or bold text.
 */
internal class SpeechFeed {
    /** What has been given out, as written. */
    private var used = ""

    val started: Boolean get() = used.isNotEmpty()

    /** The next part of [markdown], the whole answer so far; null when there is no new sentence yet. */
    fun next(markdown: String): String? {
        val all = markdown.trimStart()
        if (!all.startsWith(used)) return null
        val rest = all.substring(used.length)
        val end = ends(rest).let { ends ->
            // the voice should start soon, but not with a lone «Да.»; later the more at once the smoother
            if (started) ends.lastOrNull() else ends.firstOrNull { Speakable.of(rest.substring(0, it)).length >= FIRST }
        } ?: return null
        return take(rest.substring(0, end))
    }

    /** What is left of the finished answer; null when it is not the one given out so far. */
    fun rest(markdown: String): String? {
        val all = markdown.trimStart()
        return when {
            all.startsWith(used) -> take(all.substring(used.length))
            // a finished answer comes without the space its last word was followed by
            all.trimEnd() == used.trimEnd() -> ""
            else -> null
        }
    }

    private fun take(part: String): String {
        used += part
        return part
    }

    private fun ends(text: String): List<Int> {
        val ends = ArrayList<Int>()
        var inCode = false
        var line = 0
        for (i in text.indices) {
            if (text.startsWith(FENCE, i)) inCode = !inCode
            if (text[i] == '\n') {
                line = i + 1
                if (!inCode) ends += i + 1
            } else if (!inCode && text[i].isWhitespace() && i > line && isSentence(text.substring(line, i))) {
                ends += i + 1
            }
        }
        return ends
    }

    /** [line] up to a space: does a sentence end there, with every mark in it closed? */
    private fun isSentence(line: String): Boolean {
        val body = line.trimEnd('*', '_', '"', '»', ')')
        val mark = body.lastOrNull() ?: return false
        if (mark !in ".!?…") return false
        // «1.» of a list, «т. д.», «J. Smith»
        if (mark == '.' && body.dropLast(1).takeLastWhile { it.isLetterOrDigit() }.let { it.length < 2 || it.all(Char::isDigit) }) return false
        return line.count { it == '`' } % 2 == 0 && line.split("**").size % 2 == 1 &&
            line.lastIndexOf('[') <= maxOf(line.lastIndexOf(')'), line.lastIndexOf(']'))
    }

    private companion object {
        const val FENCE = "```"
        const val FIRST = 15
    }
}

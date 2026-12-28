package dev.vynkor.agent.agent

/** An answer without its Markdown signs, for selecting a part of it. Code stays exactly as it is. */
internal object PlainText {
    private val heading = Regex("^\\s{0,3}#{1,6}\\s+")
    private val quote = Regex("^\\s{0,3}>\\s?")
    private val tableRule = Regex("^\\s*\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)*\\|?\\s*$")
    private val tableRow = Regex("^\\s*\\|(.*)\\|\\s*$")
    private val strong = Regex("(\\*\\*|~~)(?=\\S)(.+?)(?<=\\S)\\1")
    private val code = Regex("`([^`]+)`")
    private val link = Regex("!?\\[([^\\]]+)]\\((\\S+?)\\)")

    fun of(markdown: String): String {
        var inCode = false
        return markdown.lines().mapNotNull { line ->
            when {
                line.trimStart().startsWith("```") -> {
                    inCode = !inCode
                    null
                }
                inCode -> line
                tableRule.matches(line) -> null
                else -> plain(line)
            }
        }.joinToString("\n").trim()
    }

    private fun plain(line: String): String {
        val text = line.replace(heading, "").replace(quote, "")
        val row = tableRow.find(text)?.groupValues?.get(1)?.split("|")?.joinToString(" · ") { it.trim() } ?: text
        // what is between backticks is code too
        val out = StringBuilder()
        var from = 0
        for (match in code.findAll(row)) {
            out.append(inline(row.substring(from, match.range.first))).append(match.groupValues[1])
            from = match.range.last + 1
        }
        return out.append(inline(row.substring(from))).toString()
    }

    private fun inline(text: String): String = text.replace(strong, "$2").replace(link) {
        val (label, url) = it.destructured
        if (label == url) url else "$label ($url)"
    }
}

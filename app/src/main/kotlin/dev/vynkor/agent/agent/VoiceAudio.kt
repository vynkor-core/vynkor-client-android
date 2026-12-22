package dev.vynkor.agent.agent

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** 16-bit mono WAV, the one recording format every provider accepts. */
internal object WavFile {
    private const val HEADER = 44

    fun encode(pcm: ShortArray, sampleRate: Int): ByteArray {
        val dataSize = pcm.size * 2
        val out = ByteBuffer.allocate(HEADER + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray()).putInt(HEADER - 8 + dataSize).put("WAVE".toByteArray())
        out.put("fmt ".toByteArray()).putInt(16)
        out.putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
        out.put("data".toByteArray()).putInt(dataSize)
        out.asShortBuffer().put(pcm)
        return out.array()
    }

    /**
     * Audio streamed while it is synthesized carries a placeholder length in
     * its header, which players read as "corrupt" or "hours long".
     */
    fun repaired(audio: ByteArray): ByteArray {
        if (audio.size < HEADER || tag(audio, 0) != "RIFF" || tag(audio, 8) != "WAVE") return audio
        val buffer = ByteBuffer.wrap(audio).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        while (at + 8 <= audio.size) {
            if (tag(audio, at) == "data") {
                val actual = audio.size - at - 8
                val declared = buffer.getInt(at + 4).toLong() and 0xFFFFFFFFL
                if (declared == 0L || declared > actual) {
                    buffer.putInt(at + 4, actual)
                    buffer.putInt(4, audio.size - 8)
                }
                return audio
            }
            val size = buffer.getInt(at + 4)
            if (size < 0 || size > audio.size) return audio
            at += 8 + size + (size and 1)
        }
        return audio
    }

    private fun tag(bytes: ByteArray, at: Int) = String(bytes, at, 4, Charsets.ISO_8859_1)
}

internal object VoiceSplit {
    /** Cuts a long recording at its quietest moment near each limit, so words stay whole. */
    fun audio(pcm: ShortArray, sampleRate: Int, maxSeconds: Int): List<ShortArray> {
        val limit = sampleRate * maxSeconds
        if (pcm.size <= limit) return listOf(pcm)
        val window = sampleRate / 10
        val search = minOf(sampleRate * 5, limit / 2)
        val parts = mutableListOf<ShortArray>()
        var start = 0
        while (pcm.size - start > limit) {
            var best = start + limit - window
            var quietest = Long.MAX_VALUE
            var at = start + limit - search
            while (at + window <= start + limit) {
                var energy = 0L
                for (i in at until at + window) energy += abs(pcm[i].toInt())
                if (energy < quietest) {
                    quietest = energy
                    best = at
                }
                at += window
            }
            val cut = best + window / 2
            parts += pcm.copyOfRange(start, cut)
            start = cut
        }
        parts += pcm.copyOfRange(start, pcm.size)
        return parts
    }

    /** Pieces of at most [max] characters, cut after a sentence, else a space, else anywhere. */
    fun text(text: String, max: Int): List<String> {
        val parts = mutableListOf<String>()
        var rest = text.trim()
        while (rest.length > max) {
            val head = rest.substring(0, max)
            val sentence = head.indexOfLast { it == '.' || it == '!' || it == '?' || it == '…' || it == '\n' } + 1
            val space = head.indexOfLast { it.isWhitespace() }
            var cut = when {
                sentence > max / 3 -> sentence
                space > 0 -> space
                else -> max
            }
            if (cut > 1 && rest[cut - 1].isHighSurrogate()) cut--
            rest.substring(0, cut).trim().takeIf { it.isNotEmpty() }?.let { parts += it }
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) parts += rest
        return parts
    }
}

/** Markdown turned into what should be said: no symbols, no code, no addresses. */
internal object Speakable {
    fun of(markdown: String): String = markdown
        .replace(Regex("```.*?(```|$)", RegexOption.DOT_MATCHES_ALL), "\n")
        .replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("https?://\\S+"), "")
        .replace(Regex("(?m)^\\s*\\|?[\\s:|-]*-{3,}[\\s:|-]*$"), "")
        .replace(Regex("(?m)^\\s{0,3}(#{1,6}|>|[-*+])\\s+"), "")
        .replace(Regex("\\*\\*|__|~~|`"), "")
        .replace(Regex("(?<![\\p{L}\\p{N}*])\\*(?=\\S)|(?<=\\S)\\*(?![\\p{L}\\p{N}*])"), "")
        .replace("|", " ")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\s*\\n\\s*"), "\n")
        .trim()

    /** Mostly Cyrillic letters: some providers have no voice for it. */
    fun isCyrillic(text: String): Boolean {
        val letters = text.count { it.isLetter() }
        return letters > 0 && text.count { it in '\u0400'..'\u04FF' } * 2 > letters
    }
}

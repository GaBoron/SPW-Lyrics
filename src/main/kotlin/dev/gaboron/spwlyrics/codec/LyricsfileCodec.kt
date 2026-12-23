package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource

/**
 * Parses Lyricsfile 1.0 YAML payloads (e.g. LRCLIB `lyricsfile` responses),
 * preserving word-level timestamps so complete word-synced lyrics rank as karaoke.
 */
internal object LyricsfileCodec {
    fun parse(raw: String, source: LyricsSource): LyricsDocument? {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isBlank()) return null

        val lines = normalized.split('\n')
        var section = Section.ROOT
        var instrumental = false
        val parsedLines = mutableListOf<MutableLine>()
        var currentLine: MutableLine? = null
        var lineIndent = -1
        var currentWord: MutableWord? = null
        var wordsIndent = -1
        var inWords = false
        val plainBuffer = StringBuilder()
        var plainIndent = -1
        var plainBlockMode: Char? = null

        fun flushWord() {
            val word = currentWord ?: return
            val line = currentLine
            if (line != null && word.startMs != null && word.startMs!! >= 0L && word.text != null) {
                line.words += word
            }
            currentWord = null
        }

        fun flushLine() {
            flushWord()
            val line = currentLine ?: return
            if (line.startMs != null && line.startMs!! >= 0L && !line.text.isNullOrBlank()) {
                parsedLines += line
            }
            currentLine = null
            lineIndent = -1
            wordsIndent = -1
            inWords = false
        }

        for (rawLine in lines) {
            if (section == Section.PLAIN_BLOCK) {
                if (rawLine.isBlank()) {
                    if (plainBuffer.isNotEmpty()) plainBuffer.append('\n')
                    continue
                }
                val indent = countLeadingSpaces(rawLine)
                if (plainIndent < 0) {
                    if (indent > 0) {
                        plainIndent = indent
                    } else {
                        section = Section.ROOT
                    }
                }
                if (section == Section.PLAIN_BLOCK && indent >= plainIndent) {
                    val content = rawLine.substring(plainIndent)
                    if (plainBuffer.isNotEmpty() && plainBlockMode == '>') {
                        plainBuffer.append(' ')
                    } else if (plainBuffer.isNotEmpty()) {
                        plainBuffer.append('\n')
                    }
                    plainBuffer.append(content)
                    continue
                } else {
                    section = Section.ROOT
                }
            }

            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val indent = countLeadingSpaces(rawLine)

            if (indent == 0 && !(section == Section.LINES && trimmed.startsWith("-"))) {
                flushLine()
                val key = trimmed.substringBefore(':').trim()
                val value = trimmed.substringAfter(':', "").trim()
                section = when (key) {
                    "metadata" -> Section.METADATA
                    "lines" -> Section.LINES
                    "plain" -> {
                        when {
                            value.startsWith("|") -> {
                                plainIndent = -1
                                plainBlockMode = '|'
                                Section.PLAIN_BLOCK
                            }
                            value.startsWith(">") -> {
                                plainIndent = -1
                                plainBlockMode = '>'
                                Section.PLAIN_BLOCK
                            }
                            value.isNotEmpty() && value != "null" && value != "~" -> {
                                plainBuffer.append(parseScalar(value))
                                Section.ROOT
                            }
                            else -> Section.ROOT
                        }
                    }
                    else -> Section.ROOT
                }
                continue
            }

            when (section) {
                Section.METADATA -> {
                    val key = trimmed.substringBefore(':').trim()
                    val value = trimmed.substringAfter(':', "").trim()
                    if (key == "instrumental") {
                        instrumental = value.equals("true", ignoreCase = true)
                    }
                }
                Section.LINES -> {
                    when {
                        trimmed.startsWith("-") && (lineIndent < 0 || indent <= lineIndent) -> {
                            flushLine()
                            currentLine = MutableLine()
                            lineIndent = indent
                            val rest = trimmed.removePrefix("-").trim()
                            if (rest.isNotEmpty()) assignLineField(currentLine!!, rest)
                        }
                        inWords && trimmed.startsWith("-") && indent > lineIndent -> {
                            flushWord()
                            currentWord = MutableWord()
                            if (wordsIndent < 0) wordsIndent = indent
                            val rest = trimmed.removePrefix("-").trim()
                            if (rest.isNotEmpty()) assignWordField(currentWord!!, rest)
                        }
                        inWords && currentWord != null && indent > wordsIndent -> {
                            assignWordField(currentWord!!, trimmed)
                        }
                        currentLine != null -> {
                            val key = trimmed.substringBefore(':').trim()
                            if (key == "words") {
                                inWords = true
                                wordsIndent = -1
                            } else {
                                inWords = false
                                wordsIndent = -1
                                flushWord()
                                assignLineField(currentLine!!, trimmed)
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
        flushLine()

        if (parsedLines.isNotEmpty()) {
            val lyricLines = parsedLines.map { line ->
                val startMs = line.startMs!!
                val endMs = line.endMs?.takeIf { it >= startMs }
                val words = buildWords(line.words, startMs, endMs)
                LyricLine(
                    startMs = startMs,
                    endMs = endMs,
                    text = line.text.orEmpty(),
                    words = words,
                )
            }
            return LyricsDocument(source, LyricsFormat.LRC, lyricLines)
        }

        if (instrumental) {
            return LyricsDocument(source, LyricsFormat.PLAIN, listOf(LyricLine(text = "纯音乐，请欣赏")))
        }

        val plainLines = plainBuffer.toString().lineSequence()
            .map(String::trimEnd)
            .filter(String::isNotBlank)
            .map { LyricLine(text = it) }
            .toList()
        return plainLines.takeIf { it.isNotEmpty() }?.let {
            LyricsDocument(source, LyricsFormat.PLAIN, it)
        }
    }

    private fun buildWords(rawWords: List<MutableWord>, lineStart: Long, lineEnd: Long?): List<LyricWord> {
        if (rawWords.isEmpty()) return emptyList()
        val ordered = rawWords.sortedBy { it.startMs ?: 0L }
        return ordered.mapIndexedNotNull { index, word ->
            val start = word.startMs ?: return@mapIndexedNotNull null
            val text = word.text ?: return@mapIndexedNotNull null
            if (text.isEmpty() || start < 0L) return@mapIndexedNotNull null
            val nextStart = ordered.getOrNull(index + 1)?.startMs
            val inferredEnd = when {
                word.endMs != null && word.endMs!! >= start -> word.endMs!!
                nextStart != null && nextStart >= start -> nextStart
                lineEnd != null && lineEnd >= start -> lineEnd
                else -> start
            }
            LyricWord(
                startMs = maxOf(lineStart, start).takeIf { nextStart == null || it <= nextStart } ?: start,
                endMs = maxOf(start, inferredEnd),
                text = text,
            )
        }
    }

    private fun assignLineField(line: MutableLine, pair: String) {
        val colon = pair.indexOf(':')
        if (colon <= 0) return
        val key = pair.substring(0, colon).trim()
        val value = pair.substring(colon + 1).trim()
        when (key) {
            "text" -> line.text = parseScalar(value)
            "start_ms" -> line.startMs = parseLong(value)
            "end_ms" -> line.endMs = parseLong(value)
            "words" -> Unit
        }
    }

    private fun assignWordField(word: MutableWord, pair: String) {
        val colon = pair.indexOf(':')
        if (colon <= 0) return
        val key = pair.substring(0, colon).trim()
        val value = pair.substring(colon + 1).trim()
        when (key) {
            "text" -> word.text = parseScalar(value)
            "start_ms" -> word.startMs = parseLong(value)
            "end_ms" -> word.endMs = parseLong(value)
        }
    }

    private fun parseLong(value: String): Long? {
        if (value.isEmpty() || value == "null" || value == "~") return null
        return value.toLongOrNull()
    }

    private fun parseScalar(value: String): String {
        if (value.isEmpty() || value == "null" || value == "~") return ""
        if (value.length >= 2 && value.startsWith('\'') && value.endsWith('\'')) {
            return value.substring(1, value.length - 1).replace("''", "'")
        }
        if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
            return unescapeDoubleQuoted(value.substring(1, value.length - 1))
        }
        return value
    }

    private fun unescapeDoubleQuoted(text: String): String = buildString(text.length) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\\' && i + 1 < text.length) {
                when (val next = text[++i]) {
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    '"' -> append('"')
                    '\\' -> append('\\')
                    'u' -> if (i + 4 < text.length) {
                        val hex = text.substring(i + 1, i + 5)
                        val code = hex.toIntOrNull(16)
                        if (code != null) {
                            append(code.toChar())
                            i += 4
                        } else {
                            append("\\u")
                        }
                    } else {
                        append("\\u")
                    }
                    else -> append(next)
                }
            } else {
                append(ch)
            }
            i++
        }
    }

    private fun countLeadingSpaces(line: String): Int {
        var count = 0
        while (count < line.length && line[count] == ' ') count++
        return count
    }

    private enum class Section { ROOT, METADATA, LINES, PLAIN_BLOCK }

    private class MutableLine(
        var text: String? = null,
        var startMs: Long? = null,
        var endMs: Long? = null,
        val words: MutableList<MutableWord> = mutableListOf(),
    )

    private class MutableWord(
        var text: String? = null,
        var startMs: Long? = null,
        var endMs: Long? = null,
    )
}

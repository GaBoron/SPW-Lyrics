package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsQuality
import kotlin.math.max

object SpwLyricsEncoder {
    const val VERSION = 10

    fun encode(source: LyricsDocument, delayMs: Int = 0): String {
        if (source.isInstrumental) return ""
        val document = LyricsTimingOffset.shift(source, delayMs)
        if (document.lines.isEmpty()) return ""
        if (document.quality == LyricsQuality.PLAIN) {
            return document.lines.flatMap { line ->
                listOfNotNull(line.text.takeIf(String::isNotBlank), line.secondaryText())
            }.joinToString("\n")
        }

        val occupiedStarts = mutableSetOf<Long>()
        return buildList {
            document.lines.sortedWith(compareBy<LyricLine> { it.startMs ?: Long.MAX_VALUE }.thenBy { it.background })
                .forEach { line ->
                    val originalStart = line.startMs?.coerceAtLeast(0) ?: return@forEach
                    val start = displayStart(originalStart, line.effectiveEndMs(), occupiedStarts)
                    val main = if (document.quality == LyricsQuality.KARAOKE_SYNCED && line.words.isNotEmpty()) {
                        encodeWords(line, start)
                    } else {
                        timestamp(start) + line.text + line.effectiveEndMs()?.takeIf { it > start }?.let(::timestamp).orEmpty()
                    }
                    add(main)

                    line.secondaryText()?.lineSequence()?.filter(String::isNotBlank)?.forEach { add(timestamp(start) + it) }
                }
        }.joinToString("\n")
    }

    private fun LyricLine.secondaryText(): String? {
        val translated = translation?.takeIf(String::isNotBlank)
        val romanized = romanization?.takeIf(String::isNotBlank)
        if (translated == null || romanized == null) return translated ?: romanized
        // The host consumes one secondary field per row. Keep both tracks in that field.
        return (translated.lineSequence() + romanized.lineSequence()).filter(String::isNotBlank).joinToString(" · ")
    }

    private fun displayStart(original: Long, end: Long?, occupied: MutableSet<Long>): Long {
        var display = original
        while (display in occupied && (end == null || display + 1 < end)) display++
        occupied += display
        return display
    }

    private fun encodeWords(line: LyricLine, lineStart: Long): String = buildString {
        append(timestamp(lineStart))
        val segments = timedTextSegments(line)
        line.words.forEachIndexed { index, word ->
            if (index > 0 || word.startMs > lineStart) append(inlineTimestamp(max(word.startMs, lineStart)))
            append(segments[index])
        }
        line.effectiveEndMs()?.takeIf { it > lineStart }?.let { append(timestamp(it)) }
    }

    private fun timedTextSegments(line: LyricLine): List<String> {
        var cursor = 0
        val starts = line.words.map { word ->
            if (word.text.isEmpty()) return line.words.map(LyricWord::text)
            line.text.indexOf(word.text, cursor).also { index ->
                if (index < 0) return line.words.map(LyricWord::text)
                cursor = index + word.text.length
            }
        }
        return line.words.indices.map { index ->
            val start = if (index == 0) 0 else starts[index]
            val end = starts.getOrNull(index + 1) ?: line.text.length
            line.text.substring(start, end)
        }
    }

    fun timestamp(milliseconds: Long): String = format(milliseconds, '[', ']')

    fun inlineTimestamp(milliseconds: Long): String = format(milliseconds, '<', '>')

    private fun format(milliseconds: Long, open: Char, close: Char): String {
        val safe = milliseconds.coerceAtLeast(0)
        val minutes = safe / 60_000
        val seconds = safe % 60_000 / 1_000
        val millis = safe % 1_000
        return "%c%02d:%02d.%03d%c".format(open, minutes, seconds, millis, close)
    }
}

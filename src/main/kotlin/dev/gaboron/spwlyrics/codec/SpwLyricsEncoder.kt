package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsGranularityClassifier
import dev.gaboron.spwlyrics.domain.LyricsQuality
import java.util.Locale

object SpwLyricsEncoder {
    const val VERSION = 12

    /** Keep the native document intact. SPL is only needed for normalized rows without XML. */
    internal fun preencode(source: LyricsDocument): String? =
        if (source.rawTtml == null) encode(source) else null

    internal fun playbackText(source: LyricsDocument, delayMs: Int, durationMs: Long?, encoded: String? = null): String {
        if (source.isInstrumental || source.lines.isEmpty()) return ""
        source.rawTtml?.let { return LyricsTimingOffset.playbackTtml(it, delayMs) }
        val text = if (delayMs == 0 && encoded != null) encoded else encode(source, delayMs)
        if (text.isBlank() || source.quality != LyricsQuality.PLAIN) return text

        // SPW drops untimed text and ends a lone cue after three seconds. Keep the rows together
        // for the track's duration, using the full two-digit minute range if duration is unknown.
        val end = durationMs?.takeIf { it > 0 }?.let(::timestamp) ?: "[99:59.999]"
        return text.lineSequence().filter(String::isNotBlank).mapIndexed { index, row ->
            "[00:00.000]" + row + if (index == 0) end else ""
        }.joinToString("\n")
    }

    fun encode(source: LyricsDocument, delayMs: Int = 0): String {
        if (source.isInstrumental) return ""
        val document = LyricsTimingOffset.shift(source, delayMs)
        if (document.lines.isEmpty()) return ""
        if (document.quality == LyricsQuality.PLAIN) {
            return document.lines.asSequence().flatMap { line ->
                sequenceOf(line.text).filter(String::isNotBlank) + line.secondaryLines(document.romanizationFirst)
            }.joinToString("\n")
        }

        val occupiedStarts = mutableSetOf<Long>()
        return buildList {
            document.lines.sortedWith(compareBy<LyricLine> { it.startMs ?: Long.MAX_VALUE }.thenBy { it.background })
                .forEach { line ->
                    val originalStart = line.startMs?.coerceAtLeast(0) ?: return@forEach
                    val start = displayStart(originalStart, line.effectiveEndMs(), occupiedStarts)
                    // Quality ranks whole candidates. Mixed documents still carry useful timed rows.
                    val main = if (LyricsGranularityClassifier.hasValidWordTiming(line)) {
                        encodeWords(line, start)
                    } else {
                        timestamp(start) + line.text + line.effectiveEndMs()?.takeIf { it > start }?.let(::timestamp).orEmpty()
                    }
                    add(main)

                    line.secondaryLines(document.romanizationFirst).forEach { add(timestamp(start) + it) }
                }
        }.joinToString("\n")
    }

    private fun LyricLine.secondaryLines(romanizationFirst: Boolean): Sequence<String> {
        val secondary = if (romanizationFirst) sequenceOf(romanization, translation) else sequenceOf(translation, romanization)
        return secondary.filterNotNull().flatMap(String::lineSequence).filter(String::isNotBlank)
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
            val previous = line.words.getOrNull(index - 1)
            // In SPL consecutive inline markers end the previous cell before the next one starts.
            if (previous != null && previous.endMs > maxOf(previous.startMs, lineStart) && previous.endMs < word.startMs) {
                append(inlineTimestamp(previous.endMs))
            }
            append(inlineTimestamp(maxOf(word.startMs, lineStart)))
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
        return "%c%02d:%02d.%03d%c".format(Locale.ROOT, open, minutes, seconds, millis, close)
    }
}

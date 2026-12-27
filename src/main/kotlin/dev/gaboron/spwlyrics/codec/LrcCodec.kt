package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import kotlin.math.abs

object LrcCodec : LyricCodec {
    private val lineTime = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val inlineTime = Regex("""<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private val metadata = Regex("""^\[([A-Za-z][\w-]*):(.*)]$""")

    override fun parse(raw: String, source: LyricsSource): LyricsDocument {
        var offset = 0L
        val attributes = linkedMapOf<String, MutableList<String>>()
        val parsed = mutableListOf<LyricLine>()

        raw.removePrefix("\uFEFF").lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd('\r')
            metadata.matchEntire(line.trim())?.let { match ->
                val key = match.groupValues[1].lowercase()
                val value = match.groupValues[2].trim()
                if (key == "offset") value.toLongOrNull()?.let { offset = it }
                attributes.getOrPut(key) { mutableListOf() }.add(value)
                return@forEach
            }

            StructuredLyricsMetadata.creditText(line)?.let { credit ->
                attributes.getOrPut("credits") { mutableListOf() }.add(credit)
                return@forEach
            }

            val timestamps = lineTime.findAll(line).toList()
            if (timestamps.isEmpty()) {
                if (line.isNotBlank() && !line.startsWith('[')) parsed += LyricLine(text = line)
                return@forEach
            }
            val content = line.substring(timestamps.last().range.last + 1)
            StructuredLyricsMetadata.creditText(content)?.let { credit ->
                attributes.getOrPut("credits") { mutableListOf() }.add(credit)
                return@forEach
            }
            val text = inlineTime.replace(content, "")
            val markers = inlineTime.findAll(content).toList()
            val starts = timestamps.map { it.toMillis() }
            val inlineAnchor = if (starts.size > 1 && markers.isNotEmpty()) {
                val firstMarker = markers.first().toMillis()
                starts.minBy { abs(it - firstMarker) }
            } else {
                null
            }
            starts.forEach { start ->
                val wordShift = if (inlineAnchor == null) 0L else start - inlineAnchor
                val words = parseInlineWords(content, markers, start, wordShift)
                parsed += LyricLine(
                    startMs = start,
                    text = text,
                    words = words,
                )
            }
        }

        val sorted = parsed.sortedBy { it.startMs ?: Long.MAX_VALUE }
        val completed = sorted.mapIndexed { index, line ->
            if (line.startMs == null || line.endMs != null) line else line.copy(
                endMs = line.words.maxOfOrNull(LyricWord::endMs)?.coerceAtLeast(line.startMs)
                    ?: sorted.drop(index + 1).firstNotNullOfOrNull(LyricLine::startMs),
            )
        }
        val shifted = if (offset == 0L) completed else completed.map { line ->
            val shiftedStart = line.startMs?.let { shiftTime(it, offset) }
            val shiftedEnd = line.endMs?.let { end ->
                val candidate = shiftTime(end, offset)
                if (shiftedStart != null) candidate.coerceAtLeast(shiftedStart) else candidate
            }
            line.copy(
                startMs = shiftedStart,
                endMs = shiftedEnd,
                words = line.words.map { word ->
                    val wordStart = shiftTime(word.startMs, offset)
                    val wordEnd = shiftTime(word.endMs, offset).coerceAtLeast(wordStart)
                    word.copy(startMs = wordStart, endMs = wordEnd)
                },
            )
        }
        return LyricsDocument(source, LyricsFormat.LRC, shifted, attributes)
    }

    private fun parseInlineWords(
        content: String,
        markers: List<MatchResult>,
        lineStart: Long,
        wordShift: Long,
    ): List<LyricWord> {
        if (markers.isEmpty()) return emptyList()
        val pieces = mutableListOf<Pair<Long, String>>()
        var cursor = 0
        var currentStart = lineStart
        markers.forEach { marker ->
            if (marker.range.first > cursor) {
                val text = content.substring(cursor, marker.range.first)
                if (text.isNotEmpty()) pieces += currentStart to text
            }
            currentStart = shiftTime(marker.toMillis(), wordShift)
            cursor = marker.range.last + 1
        }
        val terminalEnd = if (cursor < content.length) {
            pieces += currentStart to content.substring(cursor)
            null
        } else {
            currentStart
        }
        return pieces.filter { it.second.isNotEmpty() }.mapIndexed { index, (start, text) ->
            val wordStart = start.coerceAtLeast(0L)
            val rawEnd = pieces.getOrNull(index + 1)?.first ?: terminalEnd ?: shiftTime(wordStart, 300L)
            LyricWord(wordStart, rawEnd.coerceAtLeast(wordStart), text)
        }
    }

    private fun shiftTime(value: Long, offset: Long): Long = when {
        offset > 0 && value > Long.MAX_VALUE - offset -> Long.MAX_VALUE
        offset < 0 && value < Long.MIN_VALUE - offset -> 0L
        else -> (value + offset).coerceAtLeast(0L)
    }

    private fun MatchResult.toMillis(): Long {
        val minutes = groupValues[1].toLong()
        val seconds = groupValues[2].toLong()
        val fraction = groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0
        return minutes * 60_000 + seconds * 1_000 + fraction
    }
}

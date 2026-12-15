package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.codec.LyricEditTime
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.codec.alignmentRows
import dev.gaboron.spwlyrics.domain.EditableLyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat

/** A singer's existing words bound only that singer. Keep projection keyed to the original row. */
internal class GenerationInput(private val source: LyricsDocument) {
    private data class Row(
        val index: Int, val voice: String, val start: Long, val anchor: LongRange?,
        val partial: TtmlEditCodec.PartialAlignmentBounds? = null,
    )

    private val indices = mutableListOf<Int>()
    private val anchors: List<Row>
    val targets: List<AlignmentTarget>
    fun sourceRows(targetIndices: List<Int>) = targetIndices.map { indices[it] + 1 }

    init {
        val base = source.rawTtml?.let(TtmlEditCodec::openRaw)
        val xml = base?.let { source.alignmentRows(it) }
        val partialBounds = base?.let(TtmlEditCodec::partialAlignmentBounds).orEmpty()
        val rows = source.lines.mapIndexedNotNull { index, original ->
            if (original.sourceCredit || original.background || original.text.isBlank()) return@mapIndexedNotNull null
            val row = xml?.get(index)
            val anchor = protectedTime(index, row)
            val start = original.startMs ?: anchor?.first ?: return@mapIndexedNotNull null
            val voice = original.agent?.takeIf(String::isNotBlank) ?: row?.agent?.takeIf(String::isNotBlank)
                ?: base?.mainAgent ?: "v1"
            Row(index, voice, start, anchor, row?.id?.let(partialBounds::get))
        }.sortedBy { it.start }
        anchors = rows.filter { it.anchor != null || it.partial != null }
        val pending = mutableMapOf<Int, AlignmentTarget>()
        rows.groupBy(Row::voice).forEach { (voice, track) ->
            val nextStart = track.map(Row::start).distinct().zipWithNext().toMap()
            var lastExistingEnd = 0L
            for (row in track) {
                val locked = row.anchor ?: continue
                require(locked.first >= lastExistingEnd) {
                    "第 ${row.index + 1} 行已有逐字时间与同声部其他行重叠，已保留原歌词。"
                }
                lastExistingEnd = locked.last
            }
            val blocked = track.mapNotNull { row ->
                if (row.partial == null) row.anchor
                else {
                    // With an incomplete marker, reserve its source cue rather than guessing
                    // an unobserved endpoint or letting another line move into it.
                    val from = minOf(row.start, row.partial.first ?: row.start, row.anchor?.first ?: row.start)
                    val knownEnd = row.partial.paragraphEnd?.takeIf { it >= from }
                    val end = maxOf(knownEnd ?: nextStart[row.start] ?: Long.MAX_VALUE,
                        row.partial.last ?: from, row.anchor?.last ?: from)
                    from..end
                }
            }.sortedBy(LongRange::first)
            val intervals = mutableListOf<LongRange>()
            for (range in blocked) {
                val last = intervals.lastOrNull()
                if (last != null && range.first <= last.last) intervals[intervals.lastIndex] = last.first..maxOf(last.last, range.last)
                else intervals += range
            }
            var cursor = 0
            for (row in track) {
                if (row.anchor != null || row.partial != null) continue
                while (cursor < intervals.size && intervals[cursor].last <= row.start) cursor++
                val next = intervals.getOrNull(cursor)
                val previous = intervals.getOrNull(cursor - 1)
                val blockedAtHint = next?.takeIf { row.start > it.first && row.start < it.last }
                val lower = blockedAtHint?.last ?: previous?.last ?: 0L
                val upper = if (blockedAtHint == null) next?.first ?: Long.MAX_VALUE
                    else intervals.getOrNull(cursor + 1)?.first ?: Long.MAX_VALUE
                val line = source.lines[row.index]
                val start = row.start
                val end = line.endMs?.takeIf { it > start } ?: nextStart[start] ?: (start + 5_000)
                require(start in 0..Int.MAX_VALUE.toLong() && end in 1..Int.MAX_VALUE.toLong()) { "歌词时间超出有效范围。" }
                pending[row.index] = AlignmentTarget(
                    line.text.trim(), start, end,
                    lowerBoundMs = lower,
                    upperBoundMs = upper,
                    voice = voice,
                    // Plain LRC import often fills endMs from the next line. The original
                    // syntax is no longer available; treat an equal timestamp as a weak end.
                    explicitEnd = line.endMs?.let { it > start &&
                        !(source.format == LyricsFormat.LRC && it == nextStart[start]) } == true,
                )
            }
        }
        indices += rows.map(Row::index).filter(pending::containsKey)
        targets = indices.map(pending::getValue)
        require(targets.isNotEmpty()) { "没有可生成的逐行歌词。" }
    }

    // A styled timed container may be invisible to the playback parser, even when there are
    // ordinary timed words in the same row. Protect both without rewriting the original DOM.
    private fun protectedTime(index: Int, row: EditableLyricLine?): LongRange? {
        val words = source.lines[index].words
        var start = words.firstOrNull()?.startMs ?: Long.MAX_VALUE
        var end = words.lastOrNull()?.endMs ?: -1L
        for ((i, word) in words.withIndex()) {
            val prev = words.getOrNull(i - 1)
            require(word.startMs in 0..word.endMs &&
                (prev == null || prev.startMs <= word.startMs && prev.endMs <= word.endMs)) {
                "第 ${index + 1} 行已有逐字时间顺序冲突，已保留原歌词。"
            }
        }
        // Playback sorts words and clamps reversed ends. Validate the editor's original
        // DOM order independently so those repairs cannot hide a conflicting anchor.
        var previousStart = -1L
        var previousEnd = -1L
        for (word in row?.words.orEmpty()) {
            if (word.textRange == null) continue
            val from = requireNotNull(LyricEditTime.parse(word.start))
            val to = requireNotNull(LyricEditTime.parse(word.end))
            require(from <= to && from >= previousStart && to >= previousEnd) {
                "第 ${index + 1} 行已有 TTML 时间冲突，已保留原歌词。"
            }
            previousStart = from
            previousEnd = to
            start = minOf(start, from)
            end = maxOf(end, to)
        }
        return if (end < 0) null else start..end
    }

    fun checkAnchors(durationMs: Long) {
        for (row in anchors) {
            val lastObservedMs = maxOf(row.anchor?.last ?: 0L, row.partial?.last ?: 0L)
            require(lastObservedMs <= durationMs) {
                "第 ${row.index + 1} 行已有逐字时间超出音频范围，已保留原歌词。"
            }
        }
    }

    fun project(rows: List<List<LyricWord>>, durationMs: Long = Long.MAX_VALUE): LyricsDocument {
        require(rows.size == targets.size) { "生成结果与原歌词行数不一致。" }
        checkAnchors(durationMs)
        val updated = source.lines.toMutableList()
        val previousEnd = mutableMapOf<String, Long>()
        for ((i, index) in indices.withIndex()) {
            val original = source.lines[index]
            val target = targets[i]
            val words = rows[i].toMutableList()
            if (words.isEmpty()) continue // No reliable path: retain the complete line, including its time hint.
            require(words.joinToString("") { it.text } == target.text && words.none { it.text.isEmpty() }) {
                "第 ${index + 1} 行生成结果与原文不一致。"
            }
            var cursor = maxOf(target.lowerBoundMs, previousEnd[target.voice] ?: 0L)
            val limit = minOf(target.upperBoundMs, durationMs)
            for (word in words) {
                require(word.startMs >= cursor && word.endMs in word.startMs..limit) {
                    "第 ${index + 1} 行逐字时间越界或与同声部时序冲突，已保留原歌词。"
                }
                cursor = word.endMs
            }
            previousEnd[target.voice] = cursor
            // Tokenization ignores surrounding whitespace; the original TTML must still round-trip.
            words[0] = words.first().copy(text = original.text.takeWhile(Char::isWhitespace) + words.first().text)
            words[words.lastIndex] = words.last().copy(text = words.last().text + original.text.takeLastWhile(Char::isWhitespace))
            updated[index] = original.copy(startMs = words.first().startMs, endMs = words.last().endMs, words = words)
        }
        // LyricsGeneration patches the source DOM using these rows; never export stale XML as the result.
        return source.copy(lines = updated, rawTtml = null)
    }
}

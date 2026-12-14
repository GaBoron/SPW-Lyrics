package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.codec.LyricEditTime
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.codec.alignmentRows
import dev.gaboron.spwlyrics.domain.EditableLyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument

/** A singer's existing words bound only that singer. Keep projection keyed to the original row. */
internal class GenerationInput(private val source: LyricsDocument) {
    private data class Row(val index: Int, val voice: String, val start: Long, val anchor: LongRange?)

    private val indices = mutableListOf<Int>()
    private val anchors: List<Row>
    val targets: List<AlignmentTarget>

    init {
        val base = source.rawTtml?.let(TtmlEditCodec::openRaw)
        val xml = base?.let { source.alignmentRows(it) }
        val rows = source.lines.mapIndexedNotNull { index, original ->
            if (original.sourceCredit || original.background || original.text.isBlank()) return@mapIndexedNotNull null
            val row = xml?.get(index)
            val anchor = protectedTime(index, row)
            val start = original.startMs ?: anchor?.first ?: return@mapIndexedNotNull null
            val voice = original.agent?.takeIf(String::isNotBlank) ?: row?.agent?.takeIf(String::isNotBlank)
                ?: base?.mainAgent ?: "v1"
            Row(index, voice, start, anchor)
        }.sortedBy { it.start }
        anchors = rows.filter { it.anchor != null }
        val pending = mutableMapOf<Int, AlignmentTarget>()
        rows.groupBy(Row::voice).forEach { (voice, track) ->
            val nextStart = track.map(Row::start).distinct().zipWithNext().toMap()
            val locked = ArrayDeque(track.mapNotNull(Row::anchor))
            var endOfAnchor = 0L
            for (row in track) {
                if (row.anchor != null) {
                    require(row.anchor.first >= endOfAnchor) {
                        "第 ${row.index + 1} 行已有逐字时间与同声部其他行重叠，已保留原歌词。"
                    }
                    endOfAnchor = locked.removeFirst().last
                    continue
                }
                val line = source.lines[row.index]
                val start = row.start
                val end = line.endMs?.takeIf { it > start } ?: nextStart[start] ?: (start + 5_000)
                require(start in 0..Int.MAX_VALUE.toLong() && end in 1..Int.MAX_VALUE.toLong()) { "歌词时间超出有效范围。" }
                pending[row.index] = AlignmentTarget(
                    line.text.trim(), start, end,
                    lowerBoundMs = endOfAnchor,
                    upperBoundMs = locked.firstOrNull()?.first ?: Long.MAX_VALUE,
                    voice = voice,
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
            require(checkNotNull(row.anchor).last <= durationMs) {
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

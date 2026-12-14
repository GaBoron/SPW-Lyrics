package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument

/** Match repeats by source position. Existing timed lead vocals delimit gaps; backing vocals may overlap. */
internal class GenerationInput(private val source: LyricsDocument) {
    private val indices = mutableListOf<Int>()
    val targets: List<AlignmentTarget>

    init {
        val lines = source.lines.withIndex().filter { (_, line) ->
            !line.sourceCredit && !line.background && line.startMs != null && line.text.isNotBlank()
        }.sortedBy { it.value.startMs }
        val nextStart = lines.mapNotNull { it.value.startMs }.distinct().zipWithNext().toMap()
        val timed = lines.map { it.value }.filter { it.words.isNotEmpty() }
        var cursor = 0
        targets = lines.mapNotNull { (index, line) ->
            if (line.words.isNotEmpty()) return@mapNotNull null
            val start = requireNotNull(line.startMs)
            val end = line.endMs?.takeIf { it > start } ?: nextStart[start] ?: (start + 5_000)
            require(start in 0..Int.MAX_VALUE.toLong() && end in 1..Int.MAX_VALUE.toLong()) { "歌词时间超出有效范围。" }
            while (cursor < timed.size && timed[cursor].startMs!! < start) cursor++
            indices += index
            AlignmentTarget(
                line.text.trim(), start, end,
                lowerBoundMs = timed.getOrNull(cursor - 1)?.words?.last()?.endMs ?: 0,
                upperBoundMs = timed.getOrNull(cursor)?.words?.first()?.startMs ?: Long.MAX_VALUE,
            )
        }
        require(targets.isNotEmpty()) { "没有可生成的逐行歌词。" }
    }

    fun project(rows: List<List<LyricWord>>): LyricsDocument {
        require(rows.size == targets.size) { "生成结果与原歌词行数不一致。" }
        val updated = source.lines.toMutableList()
        for ((i, index) in indices.withIndex()) {
            val original = source.lines[index]
            val words = rows[i].toMutableList()
            require(words.isNotEmpty() && words.joinToString("") { it.text } == targets[i].text) {
                "第 ${index + 1} 行生成结果与原文不一致。"
            }
            // Tokenization ignores surrounding whitespace; the original TTML must still round-trip.
            words[0] = words.first().copy(text = original.text.takeWhile(Char::isWhitespace) + words.first().text)
            words[words.lastIndex] = words.last().copy(text = words.last().text + original.text.takeLastWhile(Char::isWhitespace))
            updated[index] = original.copy(startMs = words.first().startMs, endMs = words.last().endMs, words = words)
        }
        return source.copy(lines = updated, rawTtml = null)
    }
}

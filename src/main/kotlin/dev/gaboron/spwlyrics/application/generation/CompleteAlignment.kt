package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.codec.TimingPronunciation
import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs
import kotlin.math.roundToLong

/** Complete the draft only after fitting and retries. Estimates must never become acoustic anchors. */
internal fun completeAlignment(
    targets: List<AlignmentTarget>,
    selected: List<List<LyricWord>>,
    candidates: List<List<SongCandidate>>,
    timing: SongTimeMap,
    signal: GenerationSignal?,
    duration: Long,
    checkActive: () -> Unit,
    language: String?,
): List<List<LyricWord>> {
    if (selected.none { it.isEmpty() }) return selected
    val result = selected.toMutableList()
    // Each group is one uninterrupted interval between protected words of one singer.
    val groups = targets.indices.groupBy { i ->
        val row = targets[i]
        Triple(row.voice, row.lowerBoundMs, minOf(row.upperBoundMs, duration))
    }
    for ((bounds, indices) in groups) {
        if (indices.none { selected[it].isEmpty() }) continue
        val lower = bounds.second
        val upper = bounds.third
        val rows = indices.map { i ->
            checkActive()
            val line = targets[i]
            val start = timing.map(line.startMs)
            val end = timing.map(line.endMs)
            if (selected[i].isNotEmpty()) return@map DraftRow(i, selected[i], Evidence.SELECTED)
            val alternative = candidates[i].filter {
                val words = it.match.words
                it.validFor(line, duration) && words.first().startMs >= lower && words.last().endMs <= upper &&
                    words.first().startMs < end && words.last().endMs > start
            }.maxByOrNull { it.score - abs(it.match.words.first().startMs - start) / 2000.0 }
            if (alternative != null) DraftRow(i, alternative.match.words, Evidence.ALTERNATIVE)
            else DraftRow(i, estimateUnits(line.text, language), Evidence.PRONUNCIATION, start, end)
        }
        val count = rows.sumOf { it.words.size.toLong() }
        require(upper - lower >= count) {
            "第 ${indices.first() + 1} 行附近的受保护时间区间没有足够空间，请先检查原行时间。"
        }
        // Reserve space for every word, even when adjacent lines share an LRC timestamp.
        // Subtract the reserved spans, solve for ordered endpoints, then put the spans back.
        val perWord = minOf(45L, (upper - lower) / count)
        val reserved = rows.map { minOf(perWord * it.words.size,
            maxOf(it.words.size.toLong(), it.end - it.start)) }
        val ceiling = upper - reserved.sum()
        var offset = 0L
        val points = buildList {
            for ((i, row) in rows.withIndex()) {
                add(Placement(row.start - offset, lower, ceiling, row.evidence.weight))
                offset += reserved[i]
                add(Placement(row.end - offset, lower, ceiling, row.evidence.weight))
            }
        }
        val times = orderedTimes(points)
        offset = 0L
        for ((i, row) in rows.withIndex()) {
            checkActive()
            val from = times[2 * i] + offset
            offset += reserved[i]
            val to = times[2 * i + 1] + offset
            result[row.index] = when {
                row.evidence == Evidence.PRONUNCIATION -> fitEstimates(row.words, from, to, signal)
                row.start == from && row.end == to -> row.words
                else -> retimeWords(row.words, from, to)
            }
        }
    }
    return result
}

private enum class Evidence(val weight: Double) {
    SELECTED(64.0), ALTERNATIVE(2.0), PRONUNCIATION(1.0),
}

private data class DraftRow(
    val index: Int, val words: List<LyricWord>, val evidence: Evidence,
    val start: Long = words.first().startMs, val end: Long = words.last().endMs,
)

// Use pronunciation lengths as a relative clock. Unknown readings still own a display unit.
private fun estimateUnits(text: String, language: String?): List<LyricWord> {
    val japanese = language == "ja" || (language == null && TimingPronunciation.containsKana(text))
    val pieces = TimingPronunciation.pieces(text, japanese, splitEnglish = false)
        .filter { it.text.any(Char::isLetterOrDigit) }
    if (pieces.isEmpty()) return listOf(LyricWord(0, 1, text))
    var cursor = 0L
    return pieces.mapIndexed { i, piece ->
        val from = if (i == 0) 0 else piece.start
        val until = pieces.getOrNull(i + 1)?.start ?: text.length
        val reading = piece.reading ?: piece.text
        val weight = reading.sumOf { Dwell.of(it.lowercaseChar()).usualMs }.coerceIn(100, 600)
        val start = cursor
        cursor += weight
        LyricWord(start, cursor, text.substring(from, until))
    }
}

/** Preserve relative pauses and guarantee at least one millisecond per unit after projection. */
internal fun retimeWords(words: List<LyricWord>, from: Long, to: Long): List<LyricWord> {
    val origin = words.first().startMs
    val span = words.last().endMs - origin
    require(to - from >= words.size && span > 0)
    val scale = (to - from).toDouble() / span
    var cursor = from
    return words.mapIndexed { i, word ->
        val limit = to - (words.lastIndex - i)
        val start = (from + ((word.startMs - origin) * scale).roundToLong()).coerceIn(cursor, limit - 1)
        cursor = (from + ((word.endMs - origin) * scale).roundToLong()).coerceIn(start + 1, limit)
        word.copy(startMs = start, endMs = cursor)
    }
}

private fun fitEstimates(units: List<LyricWord>, from: Long, to: Long, signal: GenerationSignal?): List<LyricWord> {
    val words = retimeWords(units, from, to).toMutableList()
    if (signal == null) return words
    for (i in 1 until words.size) {
        val left = words[i - 1]
        val right = words[i]
        val center = right.startMs
        val radius = minOf(160L, (center - left.startMs) / 3, (right.endMs - center) / 3)
        if (radius < 10) continue
        fun score(t: Long) = signal.reliability(t) *
            (signal.onset(t) + 0.5 * signal.offset(t) + 0.25 * signal.flux(t)) -
            0.35 * abs(t - center) / radius
        val edge = (-radius / 10..radius / 10).maxBy { score(center + it * 10) } * 10 + center
        words[i - 1] = left.copy(endMs = edge)
        words[i] = right.copy(startMs = edge)
    }
    return words
}

/** Only adjust display releases after path selection. Never feed these extensions back
 * as evidence, change attacks, cross a phrase break or join separate lines. */
internal fun bridgeShortGaps(words: List<LyricWord>, signal: GenerationSignal?): List<LyricWord> {
    if (signal == null || words.size < 2) return words
    return words.mapIndexed { i, word ->
        val next = words.getOrNull(i + 1) ?: return@mapIndexed word
        val gap = next.startMs - word.endMs
        if (gap !in 1..280 || hasPhraseBreak(word.text) ||
            signal.pause(word.endMs, next.startMs) >= .55) word
        else word.copy(endMs = next.startMs)
    }
}

package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs
import kotlin.math.round

internal data class AlignmentTarget(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val lowerBoundMs: Long = 0,
    val upperBoundMs: Long = Long.MAX_VALUE,
    val voice: String = "",
    val explicitEnd: Boolean = true,
)

internal data class AlignmentPreview(val index: Int, val count: Int, val text: String, val words: List<LyricWord>)

/**
 * Fit a local intercept to the last seven confident pairs of lyric and acoustic onsets.
 * Require three examples so a single bad line cannot steer its neighbours.
 */
internal class SongTimingPrior {
    private val residuals = ArrayDeque<Long>()

    fun observe(line: AlignmentTarget, match: AcousticMatch) {
        val onset = match.words.firstOrNull()?.startMs ?: return
        val delta = onset - line.startMs
        if (match.confidence < 75 || abs(delta) > 1200) return
        if (residuals.size == 7) residuals.removeFirst()
        residuals.addLast(delta)
    }

    fun predict(line: AlignmentTarget): Long {
        val bias = if (residuals.size < 3) 0 else residuals.sorted()[residuals.size / 2]
        return line.startMs + bias
    }

    fun penalty(line: AlignmentTarget, match: AcousticMatch): Double {
        val words = match.words
        if (words.isEmpty()) return Double.POSITIVE_INFINITY
        val start = predict(line)
        val end = start + line.endMs - line.startMs
        // Allow normal lead-in and sustain, then discount hits drifting into adjacent lines.
        val drift = (abs(words.first().startMs - start) - 250).coerceAtLeast(0)
        val overrun = (words.last().endMs - end - 450).coerceAtLeast(0)
        return ((drift + overrun / 2) / 100.0).coerceAtMost(20.0)
    }
}

/** Score independent windows before fitting their results together. A late tail must not move the next search. */
internal fun alignVocals(
    pcm: FloatArray,
    targets: List<AlignmentTarget>,
    isolated: Boolean,
    checkActive: () -> Unit,
    progress: (String) -> Unit,
    preview: (AlignmentPreview) -> Unit = {},
    recognize: (FloatArray, Long, String, Long) -> AcousticMatch,
): List<List<LyricWord>> {
    val duration = round(pcm.size / 16.0).toLong()
    require(duration > 0) { "无法读取音频时长。" }
    val rms = VocalEnvelope.fromPcm(pcm, 20, checkActive)
    val onsets = if (isolated) VocalEnvelope.fromPcm(pcm, 10, checkActive) else null
    val offset = rms.estimateOffset(targets)
    val shifted = if (offset == 0L) targets else targets.map { line ->
        val start = (line.startMs + offset).coerceAtLeast(0)
        line.copy(startMs = start, endMs = maxOf(start + 300, line.endMs + offset))
    }
    val prior = SongTimingPrior()
    val results = shifted.mapIndexed { i, line ->
        checkActive()
        if (i == 0) progress("逐字对齐 · 0 / ${targets.size} 行")
        val start = prior.predict(line).coerceAtLeast(0)
        val end = start + maxOf(300, line.endMs - line.startMs)
        fun window(before: Long, after: Long, minimum: Long, limit: Long): LongRange {
            val from = maxOf(0, start - before)
            val to = minOf(duration, maxOf(end + after, start + minimum), start + limit)
            return if (isolated) rms.trim(from, to) else from..to
        }
        fun match(span: LongRange): AcousticMatch {
            checkActive()
            val first = (span.first * 16).toInt()
            val last = minOf(pcm.size, (span.last * 16).toInt())
            return recognize(pcm.copyOfRange(first, last), span.first, line.text, start)
        }
        val narrow = window(800, 450, 1500, 22_000)
        val wide = window(3000, 3000, 3000, 26_000)
        require(wide.last - wide.first >= 25) { "第 ${i + 1} 行歌词时间超出音频范围。" }
        val initial = if (narrow.last - narrow.first < 200) wide else narrow
        val first = match(initial)
        val flashes = first.words.count { it.endMs - it.startMs < 60 }
        val retry = first.words.isEmpty() || first.confidence < 58 ||
            (first.words.size >= 3 && flashes > first.words.size * 0.4)
        fun score(hit: AcousticMatch) = rms.confidence(hit.words, hit.confidence) - prior.penalty(line, hit)
        val best = if (retry && initial != wide) {
            val second = match(wide)
            if (score(second) > score(first)) second else first
        } else first
        prior.observe(line, best)
        progress("已对齐 · ${i + 1} / ${targets.size} 行")
        preview(AlignmentPreview(i, targets.size, line.text, best.words))
        best
    }
    checkActive()
    progress("正在整理时间轴…")
    return processAlignment(shifted, results, duration, rms, onsets)
}

/** Keep untouched word-timed neighbours as hard bounds, even when a wider search wins. */
internal fun processAlignment(
    targets: List<AlignmentTarget>,
    matches: List<AcousticMatch>,
    duration: Long,
    rms: VocalEnvelope,
    onsets: VocalEnvelope? = null,
): List<List<LyricWord>> {
    require(matches.size == targets.size) { "生成结果与原歌词行数不一致。" }
    var previousEnd = 0L
    return targets.mapIndexed { index, line ->
        val words = matches[index].words
        require(words.isNotEmpty()) { "第 ${index + 1} 行未匹配到发音，请检查原歌词或时间。" }
        val pauses = matches[index].pauseAfter
        val anchor = words.first().startMs
        val nextHit = matches.getOrNull(index + 1)?.words?.firstOrNull()?.startMs
        val limit = if (nextHit != null && nextHit > anchor + 250) nextHit
            else maxOf(line.startMs + 300, targets.getOrNull(index + 1)?.startMs ?: (line.endMs + 1_200))
        val start = maxOf(previousEnd, line.lowerBoundMs)
        val stop = minOf(duration, line.upperBoundMs)
        require(start in 0..stop) { "已有逐字时间与待生成行重叠，请检查原歌词。" }
        val cap = minOf(stop, maxOf(limit, start + 100, anchor + 250))
        val timed = words.constrain(start, cap)
        for (i in timed.indices) {
            val word = timed[i]
            val until = timed.getOrNull(i + 1)?.startMs ?: cap
            val end = maxOf(word.endMs, minOf(until, word.startMs + 40))
            timed[i] = word.copy(endMs = rms.extend(end, until, i == timed.lastIndex, pauses.getOrNull(i) == true))
        }
        smoothSyllables(timed, pauses)
        if (onsets != null) for (i in timed.indices) {
            val word = timed[i]
            if (i == 0 || word.startMs - timed[i - 1].endMs >= 150) timed[i] = word.copy(startMs = onsets.onset(word))
        }
        previousEnd = timed.last().endMs
        timed
    }
}

/** Retain room for the final syllables when a model window straddles the next line. */
private fun List<LyricWord>.constrain(from: Long, to: Long): MutableList<LyricWord> {
    if (isEmpty()) return mutableListOf()
    require(to - from >= size) { "逐字时间超出可用音频范围，请检查原歌词时间。" }
    val guard = minOf(60, (to - from) / size)
    var cursor = from
    return mapIndexedTo(mutableListOf()) { i, word ->
        val latest = to - guard * (size - i)
        val start = word.startMs.coerceIn(cursor, latest)
        cursor = word.endMs.coerceIn(start + 1, latest + guard)
        word.copy(startMs = start, endMs = cursor)
    }
}

package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs
import kotlin.math.exp

/**
 * Find evidence first, then choose a legal sequence. A wide-window retry is reserved for ambiguous
 * or conflicting rows; it never switches between separated and original audio.
 */
internal fun alignJoint(
    pcm: FloatArray,
    targets: List<AlignmentTarget>,
    isolated: Boolean,
    checkActive: () -> Unit,
    progress: (String) -> Unit,
    preview: (AlignmentPreview) -> Unit = {},
    recognize: (FloatArray, Long, String, Long, GenerationSignal, Double) -> List<AcousticMatch>,
): List<List<LyricWord>> {
    val duration = pcm.size / 16L
    require(duration > 0) { "无法读取音频时长。" }
    if (targets.isEmpty()) return emptyList()
    progress("正在分析声学特征…")
    val envelope = VocalEnvelope.fromPcm(pcm, 20, checkActive)
    val signal = GenerationSignal.analyze(pcm, isolated, checkActive)
    val offset = envelope.estimateOffset(targets.sortedBy { it.startMs })
    val candidates = List(targets.size) { mutableListOf<SongCandidate>() }
    val windows = List(targets.size) { mutableSetOf<Pair<Long, Long>>() }

    fun search(index: Int, expected: Long, expectedEnd: Long, wide: Boolean, tempo: Double) {
        checkActive()
        val line = targets[index]
        val tail = expectedEnd.coerceIn(expected + 300, expected + 22_000)
        val first = maxOf(0, line.lowerBoundMs, expected - if (wide) 3_000 else 850)
        val last = minOf(duration, line.upperBoundMs, maxOf(tail + if (wide) 2_500 else 550, expected + 1_450))
        if (last - first < 25 || !windows[index].add(first to last)) return

        val hits = recognize(pcm.copyOfRange((first * 16).toInt(), (last * 16).toInt()),
            first, line.text, expected, signal, tempo)
            .filter { hit -> hit.confidence.isFinite() && hit.cost.isFinite() && hit.words.isNotEmpty() &&
                hit.words.joinToString("") { it.text } == line.text &&
                hit.words.all { it.startMs >= first && it.endMs in (it.startMs + 1)..last } &&
                hit.words.zipWithNext().all { (a, b) -> a.endMs <= b.startMs } }
            .take(8)
        for (hit in hits) {
            val acoustic = (hit.confidence / 100).coerceIn(0.0, 1.0)
            // Cost includes acoustic evidence already. Use it once for ranking, and use
            // confidence independently as a stability gate, not a second term in the score.
            val candidate = SongCandidate(hit, 1 - hit.cost.coerceIn(0.0, 1.0), acoustic)
            val existing = candidates[index].indexOfFirst { it.match.words == hit.words }
            if (existing < 0) candidates[index] += candidate
            else if (candidate.score > candidates[index][existing].score) candidates[index][existing] = candidate
        }
        candidates[index].sortByDescending { it.score }
        while (candidates[index].size > 8) candidates[index].removeLast()
    }

    // Approximate relative boundary support over retained paths rather than claiming a
    // calibrated posterior. A second window reuses much of the same audio: identical paths
    // get only one vote. Spread inside the line matters even when phrase edges agree.
    fun rankedRows(): List<List<SongCandidate>> = candidates.map { row ->
        val best = row.firstOrNull()?.score ?: return@map emptyList()
        val weights = row.map { exp((it.score - best) / .08) }
        val total = weights.sum()
        row.mapIndexed { i, candidate ->
            val words = candidate.match.words
            var spread = 0.0
            for ((j, other) in row.withIndex()) {
                if (i == j) continue
                val alternative = other.match.words
                val edges = maxOf(abs(words.first().startMs - alternative.first().startMs),
                    abs(words.last().endMs - alternative.last().endMs))
                val inner = if (alternative.size != words.size) 0.0 else words.indices.sumOf { w ->
                    maxOf(abs(words[w].startMs - alternative[w].startMs),
                        abs(words[w].endMs - alternative[w].endMs)).toDouble()
                } / words.size
                spread += weights[j] * (maxOf(edges.toDouble(), inner) / 180).coerceIn(0.0, 1.0)
            }
            candidate.copy(reliability = candidate.reliability * (1 - .45 * spread / total))
        }
    }

    targets.forEachIndexed { index, line ->
        search(index, (line.startMs + offset).coerceIn(0, duration),
            (line.endMs + offset).coerceIn(0, duration), wide = false, tempo = 1.0)
        progress("搜索对齐候选 · ${index + 1} / ${targets.size} 行")
        // Live progress is provisional; only the final path is offered for saving.
        preview(AlignmentPreview(index, targets.size, line.text, candidates[index].firstOrNull()?.match?.words.orEmpty()))
    }

    val initialRows = rankedRows()
    val timing = SongTimeMap.fit(targets, initialRows, duration, offset)
    val firstPath = solveSongPath(targets, initialRows, duration, timing, checkActive, signal)
    // Estimate tempo only from sufficient reliable decoded samples, not from original line length.
    val exemplars = candidates.indices.mapNotNull { index ->
        val best = initialRows[index].firstOrNull() ?: return@mapNotNull null
        val chosen = firstPath[index]
        if (best.reliability < .76 || chosen.isEmpty() || chosen != best.match.words) return@mapNotNull null
        val durations = chosen.map { it.endMs - it.startMs }.filter { it in 30..420 }
        targets[index].let { Triple(it.voice, it.startMs, durations) }
    }
    val trackDurations = exemplars.flatMap { it.third }.sorted()
    fun tempoFor(line: AlignmentTarget): Double {
        val local = exemplars.filter { (voice, at, _) -> voice == line.voice && abs(at - line.startMs) <= 15_000 }
            .flatMap { it.third }.sorted()
        val globalScale = if (trackDurations.size >= 12) trackDurations[trackDurations.size / 2] / 130.0 else 1.0
        val localScale = if (local.size >= 8) (.65 * (local[local.size / 2] / 130.0) + .35 * globalScale) else globalScale
        return localScale.coerceIn(.65, 1.6)
    }

    // Keep at most one extra inference per row, and spend it on the worst rows first.
    data class Retry(val index: Int, val priority: Double)
    val retries = targets.mapIndexedNotNull { index, line ->
        val best = initialRows[index].firstOrNull()
        val expected = timing.map(line.startMs).coerceIn(0, duration)
        val drift = best?.let { abs(it.match.words.first().startMs - expected) } ?: 0
        val priority = when {
            best == null -> 3.0
            firstPath[index].isEmpty() -> 2.0
            best.reliability < .64 -> 1.5 - best.reliability
            drift > 650 -> (drift / 3_000.0).coerceAtMost(.80)
            else -> 0.0
        }
        Retry(index, priority).takeIf { priority > 0 }
    }.sortedByDescending { it.priority }.take(minOf(32, maxOf(3, (targets.size + 3) / 4)))
    retries.forEachIndexed { n, retry ->
        val line = targets[retry.index]
        val mapped = timing.map(line.startMs).coerceIn(0, duration)
        // When the first pass is empty, cover the original timestamps too if the fitted
        // offset is still largely the energy estimate, rather than betting on it twice.
        val expected = if (candidates[retry.index].isEmpty() && abs(mapped - line.startMs - offset) < 300)
            ((mapped + line.startMs) / 2).coerceIn(0, duration) else mapped
        progress("补查低置信歌词 · ${n + 1} / ${retries.size} 行")
        search(retry.index, expected, timing.map(line.endMs).coerceIn(0, duration), wide = true, tempo = tempoFor(line))
    }

    checkActive()
    progress("正在联合求解时间轴…")
    val finalRows = if (retries.isEmpty()) initialRows else rankedRows()
    val finalTiming = if (retries.isEmpty()) timing else SongTimeMap.fit(targets, finalRows, duration, offset)
    val ranked = withStructurePriors(targets, finalRows, signal, checkActive)
    val result = solveSongPath(targets, ranked, duration, finalTiming, checkActive, signal)
    checkActive()
    val unresolved = result.count { it.isEmpty() }
    if (unresolved > 0) progress("有 $unresolved 行缺少可靠匹配，已保留原时间，请手动校对。")
    return result
}

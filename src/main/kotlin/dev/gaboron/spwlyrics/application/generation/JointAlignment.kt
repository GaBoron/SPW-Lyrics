package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs

internal typealias AlignmentWindowDecoder = (Long?, GenerationSignal?, Double, LongRange?) -> List<AcousticMatch>

/** Internal ablation hooks for paired benchmarks, never exposed as product settings. */
internal data class JointAblations(
    val signals: Boolean = true,
    val adaptation: Boolean = true,
    val structure: Boolean = true,
    val rhythm: Boolean = true,
    val songPath: Boolean = true,
    val timeMap: Boolean = true,
    val uncertainty: Boolean = true,
    val retries: Boolean = true,
    val completeDraft: Boolean = true,
)

private data class Window(val first: Long, val last: Long) {
    val span get() = last - first
}

private data class CachedWindow(val decoder: AlignmentWindowDecoder, val priority: Double, val span: Long)

/**
 * Find evidence, then select legal sequences using the same scoring conditions for competing
 * hypotheses. Additional inference is bounded independently from cheap redecoding of cached frames.
 */
internal fun alignJoint(
    pcm: FloatArray,
    sourceTargets: List<AlignmentTarget>,
    isolated: Boolean,
    checkActive: () -> Unit,
    progress: (String) -> Unit,
    preview: (AlignmentPreview) -> Unit = {},
    prepareWindow: ((FloatArray, Long, String) -> AlignmentWindowDecoder)? = null,
    ablations: JointAblations = JointAblations(),
    language: String? = null,
    onEstimated: (List<Int>) -> Unit = {},
    recognize: ((FloatArray, Long, String, Long, GenerationSignal, Double) -> List<AcousticMatch>)? = null,
): List<List<LyricWord>> {
    require(prepareWindow != null || recognize != null) { "缺少歌词对齐解码器。" }
    val duration = pcm.size / 16L
    require(duration > 0) { "无法读取音频时长。" }
    if (sourceTargets.isEmpty()) return emptyList()
    val targets = phraseWindows(sourceTargets, language)
    progress("正在分析声学特征…")
    val signal = GenerationSignal.analyze(if (ablations.signals) pcm else FloatArray(0), isolated, checkActive)
    val audible = signal.takeIf { ablations.signals }
    val offset = if (!ablations.timeMap || !ablations.signals) 0L else
        VocalEnvelope.fromPcm(pcm, 20, checkActive).estimateOffset(targets.sortedBy { it.startMs })
    val evidence = List(targets.size) { mutableListOf<SongCandidate>() }
    val windows = List(targets.size) { mutableListOf<Window>() }
    val cached = mutableMapOf<Int, CachedWindow>()
    var cachedSpan = 0L
    val extraCountLimit = minOf(32, maxOf(3, (targets.size + 3) / 4))
    var expandedMs = 0L
    val expandedLimit = minOf(120_000, maxOf(12_000, duration / 3))

    fun bounds(index: Int, expected: Long, expectedEnd: Long, wide: Boolean): Window {
        val line = targets[index]
        val tail = expectedEnd.coerceIn(expected + 300, expected + 22_000)
        return Window(maxOf(0, line.lowerBoundMs, expected - if (wide) 3_000 else 850),
            minOf(duration, line.upperBoundMs, maxOf(tail + if (wide) 2_500 else 550, expected + 1_450)))
    }

    fun add(index: Int, window: Window, id: Int, matches: List<AcousticMatch>): Double {
        val row = evidence[index]
        val hits = matches.asSequence()
            .filter { hit -> hit.confidence.isFinite() && hit.cost.isFinite() && hit.words.isNotEmpty() &&
                hit.words.joinToString("") { it.text } == targets[index].text &&
                hit.words.all { it.startMs >= window.first && it.endMs in (it.startMs + 1)..window.last } &&
                hit.words.zipWithNext().all { (a, b) -> a.endMs <= b.startMs } }
            .take(8)
            .map { hit -> SongCandidate(hit, 1 - hit.cost.coerceIn(0.0, 1.0),
                (hit.confidence / 100).coerceIn(0.0, 1.0), window = id) }.toList()
        // Same-frame redecodes can contribute better alternatives, but not a second window vote.
        val within = row.filter { it.window == id }
        val saved = within.firstOrNull(SongCandidate::incumbent)?.match?.words
        val revised = (within + hits).sortedByDescending { it.score }
            .distinctBy { it.match.words to it.match.readings }.takePreserving(8) { it.match.words == saved }
            .map { if (it.match.words == saved) it.copy(incumbent = true) else it }
        row.removeAll { it.window == id }
        row.addAll(revised)
        return revised.firstOrNull()?.score ?: 0.0
    }

    fun keepCached(index: Int, decoder: AlignmentWindowDecoder, priority: Double, span: Long) {
        if (!ablations.retries || priority <= 0 || span > 30_000) return
        while (cached.size >= 16 || cachedSpan + span > 90_000) {
            val weakest = cached.minByOrNull { it.value.priority } ?: return
            if (weakest.value.priority >= priority) return
            cachedSpan -= weakest.value.span
            cached.remove(weakest.key)
        }
        cached[index] = CachedWindow(decoder, priority, span)
        cachedSpan += span
    }

    fun search(index: Int, expected: Long, expectedEnd: Long, wide: Boolean, tempo: Double, bracket: Window? = null) {
        checkActive()
        val full = bounds(index, expected, expectedEnd, wide)
        val window = bracket?.let { Window(maxOf(full.first, it.first), minOf(full.last, it.last)) }
            ?.takeIf { it.span >= 180 } ?: full
        if (window.span < 25 || window in windows[index]) return
        if (wide && expandedMs + window.span > expandedLimit) return
        if (wide) expandedMs += window.span
        windows[index] += window
        val samples = pcm.copyOfRange((window.first * 16).toInt(), (window.last * 16).toInt())
        val text = targets[index].text
        val prepared = prepareWindow?.invoke(samples, window.first, text)
        val line = targets[index]
        val hint = if (ablations.timeMap && expectedEnd > expected) {
            (maxOf(window.first, expected - 100)..minOf(window.last, expectedEnd + 100))
                .takeIf { it.last - it.first >= 180 }
        } else null
        val results = if (prepared != null) prepared(expected, audible, tempo, hint)
            else checkNotNull(recognize)(samples, window.first, text, expected, signal, tempo)
        val best = add(index, window, windows[index].size, results)
        if (!wide && prepared != null) {
            val hits = evidence[index]
            val margin = best - (hits.firstOrNull { candidate ->
                val first = hits.first()
                abs(candidate.match.words.first().startMs - first.match.words.first().startMs) >= 100 ||
                    abs(candidate.match.words.last().endMs - first.match.words.last().endMs) >= 100
            }?.score ?: 0.0)
            keepCached(index, prepared, 1 - best + (0.17 - margin).coerceAtLeast(0.0), window.span)
        }
    }

    fun fit(rows: List<List<SongCandidate>>) = SongTimeMap.fit(targets, rows, duration, offset,
        useTimePriors = ablations.timeMap)

    fun score(timing: SongTimeMap): AlignmentEvidence =
        if (ablations.uncertainty) estimateUncertainty(targets, evidence, duration, timing, checkActive, audible,
            windowCounts = windows.map { it.size })
        else AlignmentEvidence(evidence.map { it.sortedByDescending(SongCandidate::score)
            .distinctBy { c -> c.match.words }.takePreserving(8) { c ->
                it.any { candidate -> candidate.incumbent && candidate.match.words == c.match.words }
            } }, emptyList())

    fun solve(rows: List<List<SongCandidate>>, timing: SongTimeMap): List<List<LyricWord>> =
        if (ablations.songPath) solveSongPath(targets, rows, duration, timing, checkActive, audible)
        else greedyLegalPath(targets, rows, checkActive)

    targets.forEachIndexed { index, line ->
        search(index, (line.startMs + offset).coerceIn(0, duration),
            (line.endMs + offset).coerceIn(0, duration), wide = false, tempo = 1.0)
        progress("搜索对齐候选 · ${index + 1} / ${targets.size} 行")
        preview(AlignmentPreview(index, targets.size, line.text, evidence[index].firstOrNull()?.match?.words.orEmpty()))
    }

    val initial = score(fit(evidence))
    val initialRows = initial.rows
    val timing = fit(initialRows)
    val firstPath = solve(initialRows, timing)
    for ((index, words) in firstPath.withIndex()) {
        if (words.isEmpty()) continue
        val row = evidence[index]
        // Projected phrases can shift by up to 40 ms; recover the unshifted candidate.
        val incumbent = row.indices.mapNotNull { j ->
            val original = row[j].match.words
            val shift = words.first().startMs - original.first().startMs
            if (abs(shift) <= 40 && words.size == original.size && words.zip(original).all { (a, b) ->
                    a.text == b.text && a.startMs - b.startMs == shift && a.endMs - b.endMs == shift
                }) j to abs(shift) else null
        }.minWithOrNull(compareBy<Pair<Int, Long>> { it.second }.thenByDescending { row[it.first].score })?.first
        if (incumbent != null) row[incumbent] = row[incumbent].copy(incumbent = true)
    }
    val exemplars = learnSongPace(targets, initialRows, firstPath, audible)
    val retries = if (!ablations.retries) emptyList() else targets.indices
        .map { index ->
            val best = initialRows[index].maxByOrNull(SongCandidate::score)
            val chosen = firstPath[index]
            val expected = timing.map(targets[index].startMs)
            val drift = best?.let { abs(it.match.words.first().startMs - expected) } ?: 0
            val posterior = initial.posteriors.getOrNull(index)
            val wideBoundary = posterior?.boundary(0, end = false)?.filterValues { it >= .12 }?.keys
                ?.let { if (it.size < 2) 0L else it.max() - it.min() } ?: 0L
            val priority = when {
                best == null -> 3.0
                chosen.isEmpty() -> 2.0
                (posterior?.unresolved ?: 0.0) > .35 -> 1.15
                wideBoundary > 200 -> 1.0
                best.reliability < .66 -> 1.5 - best.reliability
                drift > 650 -> (drift / 3_000.0).coerceAtMost(.80)
                else -> 0.0
            }
            index to priority
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(extraCountLimit)
    retries.forEachIndexed { n, (index, _) ->
        checkActive()
        val line = targets[index]
        val mapped = timing.map(line.startMs).coerceIn(0, duration)
        val expected = if (evidence[index].isEmpty() && abs(mapped - line.startMs - offset) < 300)
            ((mapped + line.startMs) / 2).coerceIn(0, duration) else mapped
        val tempo = if (ablations.adaptation) exemplars.tempoAt(line) else 1.0
        progress("补查低置信歌词 · ${n + 1} / ${retries.size} 行")
        val priorEnd = (index - 1 downTo 0).firstNotNullOfOrNull { i ->
            firstPath[i].lastOrNull()?.endMs?.takeIf { targets[i].voice == line.voice }
        } ?: line.lowerBoundMs
        val nextStart = (index + 1 until targets.size).firstNotNullOfOrNull { i ->
            firstPath[i].firstOrNull()?.startMs?.takeIf { targets[i].voice == line.voice }
        } ?: line.upperBoundMs
        val bestEarlier = initialRows[index].maxByOrNull(SongCandidate::score)?.match?.words
        val collided = firstPath[index].isEmpty() && bestEarlier?.let {
            it.first().startMs + 40 < priorEnd || it.last().endMs - 40 > nextStart
        } == true
        val hint = if (collided) priorEnd..nextStart
            else if (ablations.timeMap && line.explicitEnd) {
                val start = maxOf(priorEnd, expected - 160)
                val end = minOf(nextStart, timing.map(line.endMs) + 240)
                (start..end).takeIf { end - start >= 180 }
            } else null
        var recovered = false
        val reused = cached.remove(index)
        if (reused != null) {
            val previousBest = evidence[index].maxOfOrNull(SongCandidate::score) ?: 0.0
            val attempts = listOf(expected to hint, null to hint.takeIf { collided }).distinct()
            for ((prior, range) in attempts) {
                checkActive()
                val alternative = reused.decoder(prior, audible, tempo, range)
                val best = add(index, windows[index].first(), 1, alternative)
                // Compare on the same score scale. Avoid a new model call only if the
                // recovered hypothesis also fits the occupied intervals of this voice.
                if (best >= .72 && best - previousBest >= .08 && evidence[index].any {
                    it.score >= best - .04 && it.match.words.first().startMs >= priorEnd &&
                        it.match.words.last().endMs <= nextStart
                }) {
                    recovered = true
                    break
                }
            }
        }
        // Where a phrase collided, add a bracketed hypothesis between already viable
        // neighbours. These brackets only limit this search: old candidates stay in play.
        val padding = if (ablations.adaptation) exemplars.pausePadAt(line) else 0L
        if (!recovered) search(index, expected, (timing.map(line.endMs) + padding).coerceIn(0, duration),
            wide = true, tempo = tempo, bracket = Window(priorEnd, nextStart).takeIf { collided })
    }
    cached.clear()

    checkActive()
    progress("正在联合求解时间轴…")
    if (!ablations.completeDraft && retries.isEmpty() && !ablations.structure && !ablations.rhythm) return firstPath
    val preliminary = if (retries.isEmpty()) initialRows else score(timing).rows
    val finalTiming = if (retries.isEmpty()) timing else fit(preliminary)
    val ranked = withStructurePriors(targets, preliminary, signal, checkActive,
        repeats = ablations.structure, rhythm = ablations.rhythm)
    val result = solve(if (ablations.uncertainty) ranked.map(::discountUnsupportedInteriorDrift) else ranked, finalTiming)
    checkActive()
    if (!ablations.completeDraft) return result
    val estimated = result.indices.filter { result[it].isEmpty() }
    val complete = if (estimated.isEmpty()) result else {
        progress("正在补齐 ${estimated.size} 行逐字时间…")
        completeAlignment(targets, result, ranked, finalTiming, audible, duration, checkActive, language)
            .also { onEstimated(estimated) }
    }
    return complete.mapIndexed { index, words ->
        val display = bridgeShortGaps(words, audible)
        if (display != result[index]) preview(AlignmentPreview(index, targets.size, targets[index].text, display))
        display
    }
}

/** A wider near-tie must earn a large move inside an otherwise stable phrase. */
internal fun discountUnsupportedInteriorDrift(row: List<SongCandidate>): List<SongCandidate> {
    val incumbent = row.firstOrNull { it.incumbent && it.reliability >= .30 } ?: return row
    val original = incumbent.match.words
    if (original.size < 2) return row
    return row.map { candidate ->
        val revised = candidate.match.words
        val gain = candidate.score - incumbent.score
        val olderAgreement = incumbent.windowAgreement
        val newAgreement = candidate.windowAgreement
        if (candidate.incumbent || candidate.window == incumbent.window || revised.size != original.size ||
            gain !in 0.0..0.05 || olderAgreement == null || newAgreement == null ||
            newAgreement > olderAgreement + .035 ||
            abs(revised.first().startMs - original.first().startMs) > 180 ||
            abs(revised.last().endMs - original.last().endMs) > 180) candidate
        else {
            val drift = original.zip(revised).maxOf { (a, b) -> maxOf(abs(a.startMs - b.startMs), abs(a.endMs - b.endMs)) }
            val cost = .032 * ((drift - 450) / 450.0).coerceIn(0.0, 1.0)
            candidate.copy(score = (candidate.score - cost).coerceAtLeast(0.0))
        }
    }
}

/** Ablating joint selection must not also ablate hard legality. */
private fun greedyLegalPath(
    targets: List<AlignmentTarget>,
    rows: List<List<SongCandidate>>,
    checkActive: () -> Unit,
): List<List<LyricWord>> {
    val endByVoice = mutableMapOf<String, Long>()
    return targets.mapIndexed { i, target ->
        checkActive()
        val from = maxOf(target.lowerBoundMs, endByVoice[target.voice] ?: 0L)
        val words = rows[i].filter { it.score >= .30 && it.reliability >= .15 }
            .maxByOrNull { if (it.match.words.first().startMs >= from) it.score else -1.0 }
            ?.match?.words.orEmpty().takeIf { it.isNotEmpty() && it.first().startMs >= from }.orEmpty()
        words.lastOrNull()?.let { endByVoice[target.voice] = it.endMs }
        words
    }
}

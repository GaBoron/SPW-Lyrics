package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlin.math.abs

/** Shrink song/voice estimates toward the model-neutral prior; never learn from rejected lines. */
internal class SongPace(private val examples: List<PaceObservation>) {
    private val global = quantile(examples.flatMap { it.rates }, .50, 12, 1.0)
    private val globalPause = quantile(examples.flatMap { it.pauses }, .75, 5, 0.0)

    private fun local(line: AlignmentTarget) = examples.asSequence()
        .filter { it.voice == line.voice && abs(it.onset - line.startMs) <= 15_000 }

    fun tempoAt(line: AlignmentTarget): Double {
        val rates = local(line).flatMap { it.rates }.toList()
        return quantile(rates, .50, 8, global).coerceIn(.65, 1.6)
    }

    fun pausePadAt(line: AlignmentTarget): Long {
        val pauses = local(line).flatMap { it.pauses }.toList()
        val localPause = quantile(pauses, .75, 4, globalPause)
        return (.5 * localPause).toLong().coerceIn(0, 400)
    }

    private fun quantile(values: List<Double>, fraction: Double, minimum: Int, prior: Double): Double {
        if (values.size < minimum) return prior
        val value = values.sorted()[((values.size - 1) * fraction).toInt()]
        val weight = values.size.toDouble() / (values.size + minimum)
        return prior + weight * (value - prior)
    }
}

internal data class PaceObservation(val voice: String, val onset: Long, val rates: List<Double>, val pauses: List<Double>)

// Undo only a rigid projection. A rejected alternative must not lend its confidence
// to a selected phrase, even if its individual boundaries are all close.
private fun acceptedEvidence(words: List<LyricWord>, row: List<SongCandidate>): SongCandidate? {
    if (words.isEmpty()) return null
    return row.filter { candidate ->
        val raw = candidate.match.words
        if (raw.size != words.size) return@filter false
        val shift = words.first().startMs - raw.first().startMs
        abs(shift) <= 40 && words.indices.all { i ->
            words[i].text == raw[i].text && words[i].startMs - raw[i].startMs == shift &&
                words[i].endMs - raw[i].endMs == shift
        }
    }.minByOrNull { abs(words.first().startMs - it.match.words.first().startMs) }
        ?.takeIf { it.reliability >= .74 && it.score >= .64 }
}

internal fun learnSongPace(
    targets: List<AlignmentTarget>,
    candidates: List<List<SongCandidate>>,
    accepted: List<List<LyricWord>>,
    signal: GenerationSignal?,
): SongPace = SongPace(targets.indices.mapNotNull { index ->
    val line = targets[index]
    val words = accepted[index]
    val evidence = acceptedEvidence(words, candidates[index]) ?: return@mapNotNull null
    val rates = words.mapIndexedNotNull { i, word ->
        val span = word.endMs - word.startMs
        val reading = evidence.match.readings.getOrNull(i)
        val baseline = if (reading.isNullOrEmpty()) 130.0 else 65.0 + 35.0 * reading.length
        // Very long notes and unusually tight consonants are valid, but poor rate references.
        val ratio = span / baseline
        ratio.takeIf { span in 30..600 && it in .40..2.1 }
    }
    val pauses = words.zipWithNext().mapIndexedNotNull { i, (before, after) ->
        val gap = after.startMs - before.endMs
        gap.toDouble().takeIf { gap in 100..900 && evidence.match.pauseAfter.getOrNull(i) == true &&
            (signal?.pause(before.endMs, after.startMs) ?: 0.0) >= .64 }
    }.toMutableList()
    if (index < targets.lastIndex && targets[index + 1].voice == line.voice) {
        val next = accepted[index + 1].firstOrNull()
        if (next != null && acceptedEvidence(accepted[index + 1], candidates[index + 1]) != null) {
            val gap = next.startMs - words.last().endMs
            if (gap in 120..1_100 && (signal?.pause(words.last().endMs, next.startMs) ?: 0.0) >= .74)
                pauses += gap.toDouble()
        }
    }
    PaceObservation(line.voice, line.startMs, rates, pauses)
})

/**
 * A next cue can be across an instrumental break, especially for alternating singers.
 * Estimate a conservative phrase length from the faster half of the song. A spare beat
 * and the decoder's search padding leave room for sustained endings and slower sections.
 * This is a search prior only. Never move an explicit release or a protected bound.
 */
internal fun phraseWindows(lines: List<AlignmentTarget>, language: String?): List<AlignmentTarget> {
    if (lines.all { it.explicitEnd }) return lines
    val sizes = lines.map { line -> AlignmentPronunciation.units(line.text, language).size + 1 }
    val rates = lines.indices.mapNotNull { i ->
        val span = lines[i].endMs - lines[i].startMs
        if (sizes[i] < 4 || span < 500) null else span / sizes[i]
    }.sorted()
    // A small number of long gaps must not set the tempo for the entire recording.
    val beat = if (rates.size < 6) 420L else rates[rates.size / 3].coerceIn(220L, 550L)
    // Brief phrases can still carry several seconds of melisma. Preserve ordinary
    // short cue intervals before treating the next cue as a distant upper bound.
    return lines.mapIndexed { i, line ->
        val limit = line.startMs + maxOf(4_500L, beat * sizes[i] * 5 / 4)
        if (line.explicitEnd || line.endMs <= limit) line else line.copy(endMs = limit)
    }
}

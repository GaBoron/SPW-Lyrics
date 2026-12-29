package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import kotlin.math.abs

internal object SecondaryLyricsAligner {
    fun align(
        originals: List<LyricLine>,
        secondary: List<LyricLine>,
        toleranceMs: Long,
    ): List<LyricLine?> {
        if (secondary.isEmpty()) return List(originals.size) { null }
        val hasTimed = secondary.any { it.startMs != null }
        val timed = secondary
            .filter { it.startMs != null && !LyricsContentFilter.isPlaceholderSecondaryText(it.text) }
            .sortedBy { it.startMs }
        if (timed.isEmpty()) {
            if (hasTimed) return List(originals.size) { null }
            if (secondary.size == originals.size) {
                return secondary.map { line ->
                    line.takeUnless { LyricsContentFilter.isPlaceholderSecondaryText(it.text) }
                }
            }
            val usable = secondary.filter { !LyricsContentFilter.isPlaceholderSecondaryText(it.text) }
            return if (usable.size == originals.size) usable else List(originals.size) { null }
        }

        var cursor = 0
        return originals.mapIndexed { originalIndex, original ->
            val start = original.startMs ?: return@mapIndexed null
            val nextStart = originals.drop(originalIndex + 1).firstNotNullOfOrNull(LyricLine::startMs)
            while (cursor < timed.size && timed[cursor].startMs!! < start - toleranceMs) cursor++

            var bestIndex = -1
            var bestDistance = Long.MAX_VALUE
            var index = cursor
            while (index < timed.size) {
                val candidateStart = timed[index].startMs!!
                if (candidateStart > start + toleranceMs) break
                val distance = abs(candidateStart - start)
                if (nextStart != null && abs(candidateStart - nextStart) < distance) break
                if (distance < bestDistance) {
                    bestDistance = distance
                    bestIndex = index
                }
                index++
            }
            if (bestIndex < 0) null else timed[bestIndex].also { cursor = bestIndex + 1 }
        }
    }
}

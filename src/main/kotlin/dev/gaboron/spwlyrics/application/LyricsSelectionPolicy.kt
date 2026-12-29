package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.domain.LyricsQualityProfile
import dev.gaboron.spwlyrics.domain.LyricsQualityRanking
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.RankedLyric

/** Ranks fetched candidates by parsed lyric quality, match confidence, and internal source priority. */
internal object LyricsSelectionPolicy {
    fun select(candidates: List<FetchedLyrics>): FetchedLyrics? =
        candidates.minWithOrNull(Comparator { left, right -> compare(left, right) })

    fun compare(left: FetchedLyrics, right: FetchedLyrics): Int =
        LyricsQualityRanking.compare(left.toRanked(), right.toRanked())

    /** Small coverage changes can cross a bucket boundary without a visible improvement. */
    fun canReplace(current: LyricsQualityProfile, replacement: LyricsQualityProfile): Boolean {
        if (LyricsQualityRanking.compareQuality(replacement, current) >= 0) return false
        if (current.hasRealLyrics != replacement.hasRealLyrics ||
            current.timelineHealthy != replacement.timelineHealthy || current.bodyComplete != replacement.bodyComplete ||
            current.spanHealthy != replacement.spanHealthy || current.anomalyBucket != replacement.anomalyBucket ||
            current.quality != replacement.quality
        ) return true
        return replacement.timingCoverage - current.timingCoverage >= 0.05 ||
            replacement.endTimingCoverage - current.endTimingCoverage >= 0.10 ||
            replacement.hasTranslation && !current.hasTranslation ||
            replacement.secondaryRichness > current.secondaryRichness ||
            replacement.secondaryCoverageBucket > current.secondaryCoverageBucket ||
            replacement.structuralRichness > current.structuralRichness
    }

    fun shouldUpgrade(profile: LyricsQualityProfile, enabledSources: Set<LyricsSource>): Boolean =
        enabledSources.any { it != LyricsSource.LOCAL && it.hasLyrics } && !profile.isSufficientlyGood

    /** Keep other sources in contention until no pending source can win on quality. */
    fun canStopEarly(best: FetchedLyrics, pendingSources: List<LyricsSource>): Boolean =
        pendingSources.isEmpty() || (best.profile.isAbsoluteCeiling && best.sameRecording &&
            best.matchScore >= 1.0 && pendingSources.none { it.priority < best.candidate.source.priority })

    private fun FetchedLyrics.toRanked() = RankedLyric(
        profile = profile,
        matchScore = matchScore,
        sameRecording = sameRecording,
        source = candidate.source,
    )
}

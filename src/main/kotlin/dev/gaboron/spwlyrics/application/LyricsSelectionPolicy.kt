package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.domain.LyricsQualityProfile
import dev.gaboron.spwlyrics.domain.LyricsQualityRanking
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.RankedLyric

/** Ranks fetched candidates by parsed lyric quality, match confidence, and internal source priority. */
internal object LyricsSelectionPolicy {
    private val PRIMARY_SOURCES = setOf(
        LyricsSource.AMLL,
        LyricsSource.QQ,
        LyricsSource.KUGOU,
        LyricsSource.NETEASE,
    )

    fun select(candidates: List<FetchedLyrics>): FetchedLyrics? =
        candidates.minWithOrNull(Comparator { left, right -> compare(left, right) })

    fun compare(left: FetchedLyrics, right: FetchedLyrics): Int =
        LyricsQualityRanking.compare(left.toRanked(), right.toRanked())

    fun canReplace(current: RankedLyric, replacement: RankedLyric): Boolean =
        LyricsQualityRanking.compare(replacement, current) < 0

    fun shouldUpgrade(profile: LyricsQualityProfile, enabledSources: Set<LyricsSource>): Boolean =
        enabledSources.any { it != LyricsSource.LOCAL && it.hasLyrics } && !profile.isSufficientlyGood

    /**
     * Stops remaining queued or in-flight requests once the best result is unbeatable or already
     * satisfies the quality threshold and remaining slower sources are unlikely to upgrade it.
     */
    fun canStopEarly(best: FetchedLyrics, pendingSources: List<LyricsSource>): Boolean {
        if (pendingSources.isEmpty()) return true
        val profile = best.profile
        if (profile.isAbsoluteCeiling &&
            pendingSources.none { it.priority < best.candidate.source.priority }
        ) {
            return true
        }
        if (!profile.isSufficientlyGood) return false
        if (best.candidate.source == LyricsSource.AMLL &&
            best.sameRecording &&
            (profile.structuralRichness >= 1 || profile.secondaryRichness == 2)
        ) {
            return true
        }
        val primaryPending = pendingSources.any { it in PRIMARY_SOURCES }
        if (!primaryPending && (
                profile.structuralRichness >= 1 ||
                    best.candidate.source == LyricsSource.AMLL ||
                    best.sameRecording
                )
        ) {
            return true
        }
        return profile.secondaryRichness == 2 &&
            pendingSources.none { it.priority < best.candidate.source.priority }
    }

    private fun FetchedLyrics.toRanked() = RankedLyric(
        profile = profile,
        matchScore = matchScore,
        sameRecording = sameRecording,
        source = candidate.source,
    )
}

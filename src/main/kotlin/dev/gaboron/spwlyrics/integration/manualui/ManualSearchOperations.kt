package dev.gaboron.spwlyrics.integration.manualui

import dev.gaboron.spwlyrics.application.ResolvedLyrics
import dev.gaboron.spwlyrics.application.ManualLyricsSelection
import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsContentMode
import dev.gaboron.spwlyrics.domain.LyricsPreferences
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsPlaybackContent
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus

/** Keeps the window independent of host APIs, cache storage, and matching rules. */
internal interface ManualSearchOperations {
    fun currentQuery(): TrackQuery?
    fun candidateSort(): String = "PREFERENCE"
    fun saveCandidateSort(value: String): Boolean = true
    fun searchSource(): String? = null
    fun saveSearchSource(value: String?): Boolean = true
    fun defaultContentMode(): LyricsContentMode = LyricsContentMode.DEFAULT
    fun enabledSources(): Set<LyricsSource> = LyricsPreferences.DEFAULT_ENABLED_SOURCES
    fun applied(query: TrackQuery): ManualLyricsSelection?
    fun currentLyrics(query: TrackQuery): LyricsDocument? = null
    fun search(query: TrackQuery, keywords: String, source: LyricsSource?,
        onStatus: (ProviderSearchStatus) -> Unit): List<CandidateScore>
    fun preview(candidate: LyricsCandidate): ResolvedLyrics?
    fun automatic(query: TrackQuery): ResolvedLyrics?
    fun inspect(candidates: List<LyricsCandidate>, report: (LyricsCandidate) -> Unit)
    fun apply(query: TrackQuery, candidate: LyricsCandidate, content: LyricsPlaybackContent): Boolean
    fun useLocal(query: TrackQuery): Boolean
    fun useAutomatic(query: TrackQuery): Boolean
    fun delay(query: TrackQuery): Int
    fun setDelay(query: TrackQuery, delayMs: Int): Boolean
    fun metadata(candidate: LyricsCandidate): LyricsCandidate
    fun chorus(query: TrackQuery): TrackChorus? = null
    fun candidateChorus(candidate: LyricsCandidate, durationMs: Long?): TrackChorus? = null
    fun editMetadata(query: TrackQuery, candidate: LyricsCandidate, document: LyricsDocument?, preserveDraft: Boolean)
}

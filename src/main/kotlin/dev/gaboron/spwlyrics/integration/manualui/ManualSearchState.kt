package dev.gaboron.spwlyrics.integration.manualui

import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.domain.LyricsPlaybackContent
import dev.gaboron.spwlyrics.domain.LyricsPreferences
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.storage.LyricsDelaySettings

internal data class ManualSearchState(
    val query: TrackQuery? = null,
    val metadataOnly: Boolean = false,
    val importTiming: ((LyricsDocument) -> Unit)? = null,
    val keywords: String = "",
    val source: LyricsSource? = null,
    val sort: CandidateSort = CandidateSort(),
    val typeFilter: CandidateType = CandidateType.ALL,
    val candidates: List<CandidateScore> = emptyList(),
    val automatic: CandidateScore? = null,
    val applied: CandidateScore? = null,
    val appliedContent: LyricsPlaybackContent = LyricsPlaybackContent(),
    val currentDocument: LyricsDocument? = null,
    val currentMainAgent: String = "v1",
    val automaticDocument: LyricsDocument? = null,
    val matchingAutomatic: Boolean = false,
    val sourceStatuses: Map<LyricsSource, ProviderSearchStatus> = ProviderSearchStatus.unchecked(LyricsPreferences.DEFAULT_ENABLED_SOURCES),
    val selected: CandidateScore? = null,
    val document: LyricsDocument? = null,
    val lyricsMetadata: Map<String, List<String>> = emptyMap(),
    val chorus: TrackChorus? = null,
    val selectedChorus: TrackChorus? = null,
    val previewMainAgent: String = "v1",
    val delayText: String = "0",
    val savedDelay: Int = 0,
    val readingTrack: Boolean = true,
    val searching: Boolean = false,
    val previewing: Boolean = false,
    val mutating: Boolean = false,
    val searched: Boolean = false,
    val status: String = "正在读取当前歌曲…",
    val error: Boolean = false,
) {
    val delayValue: Int? get() = delayText.toIntOrNull()?.takeIf {
        it in LyricsDelaySettings.MIN_MS..LyricsDelaySettings.MAX_MS
    }
    val busy: Boolean get() = readingTrack || searching || previewing || mutating
    val canSearch: Boolean get() = query != null && !readingTrack && !searching && !mutating
    val canMutate: Boolean get() = query != null && !busy && !metadataOnly

    fun isAutomatic(row: CandidateScore): Boolean = automatic?.candidate?.let { sameCandidate(it, row.candidate) } == true
    fun isApplied(row: CandidateScore): Boolean = applied?.candidate?.let { sameCandidate(it, row.candidate) } == true
    val selectedIsApplied: Boolean get() = selected?.let(::isApplied) == true
    val effectiveChorus: TrackChorus? get() = selectedChorus ?: chorus

    fun appliedContentIn(available: Set<LyricsPart>): LyricsPlaybackContent? =
        appliedContent.takeIf { selectedIsApplied }?.availableIn(available)
}

package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase

interface LyricsProvider {
    val source: LyricsSource
    /** Soft budget for metadata lookup and lyric fetch; individual HTTP requests remain bounded. */
    val automaticSearchBudgetMillis: Long get() = 12_000
    /** Local configuration only; this check must never wait for network work. */
    fun configurationStatus(): ProviderSearchStatus? = null
    fun automaticSearchQueries(query: TrackQuery): List<String> = query.searchQueries()
    fun search(query: TrackQuery, keywords: String, limit: Int = 20): List<LyricsCandidate>
    fun searchManual(query: TrackQuery, keywords: String, limit: Int = 20): List<LyricsCandidate> =
        search(query, keywords, limit)
    fun searchManual(query: TrackQuery, keywords: String, limit: Int,
        onStatus: (ProviderSearchStatus) -> Unit): List<LyricsCandidate> =
        searchManual(query, keywords, limit).also {
            onStatus(ProviderSearchStatus(source, ProviderSearchPhase.AVAILABLE,
                if (it.isEmpty()) "请求成功，没有匹配候选。" else "请求成功，找到 ${it.size} 个候选。"))
        }
    fun fetch(candidate: LyricsCandidate): LyricsDocument?
    fun metadata(candidate: LyricsCandidate): LyricsCandidate = candidate
}

/** Local indexes can yield a cached shortlist and then a refreshed one for the same search. */
internal interface IndexedLyricsProvider : LyricsProvider {
    fun automaticBatches(query: TrackQuery, deadlineNanos: Long, onlyUnchecked: Boolean): Sequence<List<LyricsCandidate>>
}

class LocalLyricsProvider : LyricsProvider {
    override val source: LyricsSource = LyricsSource.LOCAL
    override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> = emptyList()
    override fun fetch(candidate: LyricsCandidate): LyricsDocument? = null
}

package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.application.CurrentLyricsSelection
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.util.UUID

/** Structured line metadata exposed to in-process consumers so secondary roles survive SPL encoding. */
internal data class CurrentLyricsLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val translation: String,
    val romanization: String,
    val background: Boolean,
    val agent: String,
)

/** Immutable snapshot derived from the active track and selection slot without starting searches. */
internal data class CurrentLyricsSnapshot(
    val sessionId: String,
    val revision: Long,
    val trackRevision: Long,
    val query: TrackQuery,
    val origin: String,
    val source: String,
    val sourceName: String,
    val format: String,
    val ttml: String,
    val spl: String,
    val lines: List<CurrentLyricsLine>,
    val offsetMs: Long,
    val trackOffsetMs: Long,
    val sourceOffsetMs: Long,
    val jmxStatus: String,
    val localStatus: String,
    val updating: Boolean,
    val updatedAtNanos: Long,
    val chorus: TrackChorus? = null,
)

/** Wrapper carrying session/revision even when playback is stopped and no track is active. */
internal data class CurrentLyricsObservation(
    val sessionId: String,
    val revision: Long,
    val trackRevision: Long,
    val snapshot: CurrentLyricsSnapshot?,
)

/** Shared read-only state tracker for JMX CurrentLyrics and the optional HTTP/SSE Local Lyrics API. */
internal class CurrentLyricsState(
    private val current: () -> TrackQuery?,
    private val selection: () -> CurrentLyricsSelection?,
    private val original: (TrackQuery, Boolean) -> LyricsDocument?,
    private val chorus: (TrackQuery) -> TrackChorus? = { null },
) {
    private data class View(
        val query: TrackQuery,
        val selected: CurrentLyricsSelection?,
        val document: LyricsDocument?,
        val chorus: TrackChorus?,
    )
    private data class Identity(val query: TrackQuery, val generation: Long)

    private val lock = Any()
    private val reads = Any()
    val sessionId: String = UUID.randomUUID().toString()
    @Volatile private var closed = false
    private var identity: Identity? = null
    private var view: View? = null
    private var cached: CurrentLyricsSnapshot? = null
    private var revision = 0L
    private var trackRevision = 0L

    fun observe(): CurrentLyricsObservation = synchronized(reads) {
        val observed = readView()
        synchronized(lock) {
            if (closed || observed == null) {
                if (view != null) {
                    revision++
                    trackRevision++
                }
                view = null
                identity = null
                cached = null
                return@synchronized CurrentLyricsObservation(sessionId, revision, trackRevision, null)
            }
            val nextIdentity = Identity(observed.query, observed.selected?.trackGeneration ?: -1)
            if (identity != nextIdentity) {
                identity = nextIdentity
                trackRevision++
            }
            if (view != observed || cached == null) {
                view = observed
                revision++
                cached = encode(observed)
            }
            CurrentLyricsObservation(sessionId, revision, trackRevision, cached)
        }
    }

    fun read(): CurrentLyricsSnapshot? = observe().snapshot

    fun currentQueryIfActive(): TrackQuery? = synchronized(lock) {
        if (closed) null else view?.query
    }

    fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                if (view != null) {
                    revision++
                    trackRevision++
                }
                view = null
                identity = null
                cached = null
            }
        }
    }

    /** Never starts a provider request; recheck ownership after reading the slot or external lyrics. */
    private fun readView(): View? = runCatching {
        repeat(2) {
            if (closed) return null
            val query = current() ?: return null
            val selected = selection()?.takeIf { sameTrack(it.query, query) }
            // External source lyrics may be revoked without changing the track identity. Read their
            // current revision even when the load coordinator still holds a previously converted copy.
            val externalOriginal = query.isExternalPlayback && selected?.document?.source == LyricsSource.LOCAL
            val document = if (selected?.followingHost == true || externalOriginal) {
                original(query, selected.embedded)
            } else selected?.document
            val trackChorus = runCatching { chorus(query) }.getOrNull()
            if (sameTrack(query, current()) && selection()?.takeIf { sameTrack(it.query, query) } == selected && !closed) {
                return View(query, selected, document, trackChorus)
            }
        }
        null
    }.getOrNull()

    private fun encode(value: View): CurrentLyricsSnapshot {
        val query = value.query
        val selected = value.selected
        val document = value.document
        val instrumental = document != null && document.isInstrumental
        val empty = document != null && (document.lines.isEmpty() || instrumental)
        val raw = document?.rawTtml.orEmpty().takeUnless { empty }.orEmpty()
        // Never apply per-track/external offsets to TTML, SPL or structured lines here; clients apply offsetMs once.
        val spl = if (document == null || empty) "" else SpwLyricsEncoder.encode(document)
        val lines = if (document == null || empty) {
            emptyList()
        } else {
            document.lines.take(20_000).map { line ->
                CurrentLyricsLine(
                    startMs = line.startMs ?: -1L,
                    endMs = line.effectiveEndMs() ?: -1L,
                    text = line.text,
                    translation = line.translation.orEmpty(),
                    romanization = line.romanization.orEmpty(),
                    background = line.background,
                    agent = line.agent.orEmpty(),
                )
            }
        }
        val trackOffset = selected?.delayMs?.toLong() ?: 0L
        val sourceOffset = (document?.metadata?.get(EXTERNAL_SOURCE_OFFSET)?.firstOrNull()?.toLongOrNull() ?: 0L)
            .coerceIn(-600_000, 600_000)
        val follows = selected?.followingHost == true
        val local = follows || document?.source == LyricsSource.LOCAL
        val jmxStatus = when {
            document != null -> if (empty) "empty" else "ready"
            selected?.updating == true -> "loading"
            follows -> "following_host"
            else -> "unavailable"
        }
        val localStatus = when {
            instrumental -> "instrumental"
            document != null && document.lines.isEmpty() -> "empty"
            document != null -> "ready"
            selected?.updating == true -> "loading"
            follows -> "following_host"
            else -> "unavailable"
        }
        return CurrentLyricsSnapshot(
            sessionId = sessionId,
            revision = revision,
            trackRevision = trackRevision,
            query = query,
            origin = if (local && query.isExternalPlayback) "external" else if (local) "host" else "plugin",
            source = document?.source?.name ?: "",
            sourceName = if (local && query.isExternalPlayback && document != null) query.playbackProvider
                else document?.source?.displayName.orEmpty(),
            format = when {
                document == null -> ""
                empty -> "empty"
                raw.isNotEmpty() -> "ttml"
                document.quality == LyricsQuality.PLAIN -> "plain"
                else -> "lrc"
            },
            ttml = raw,
            spl = spl,
            lines = lines,
            offsetMs = (trackOffset + sourceOffset).coerceIn(-600_000, 600_000),
            trackOffsetMs = trackOffset,
            sourceOffsetMs = sourceOffset,
            jmxStatus = jmxStatus,
            localStatus = localStatus,
            updating = selected?.updating == true,
            updatedAtNanos = System.nanoTime(),
            chorus = value.chorus,
        )
    }

    private fun sameTrack(left: TrackQuery, right: TrackQuery?): Boolean = right != null &&
        left.key == right.key && left.trackId == right.trackId && left.playbackProvider == right.playbackProvider &&
        left.playbackSessionId == right.playbackSessionId && left.playbackTrackRevision == right.playbackTrackRevision &&
        left.playbackObjectName == right.playbackObjectName
}

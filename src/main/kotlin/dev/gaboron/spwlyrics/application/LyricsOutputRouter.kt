package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Implementations are called exclusively on the output worker, never in a playback/UI callback. */
interface LyricsOutputSink : AutoCloseable {
    /** Changes when an output reconnects, even if the selection stays the same. */
    fun connectionState(query: TrackQuery): Any?
    fun updateExternal(query: TrackQuery, document: LyricsDocument?, offsetMs: Int)
    fun updateFooter(query: TrackQuery, document: LyricsDocument?)
}

data class LyricsOutputSelection(val query: TrackQuery, val document: LyricsDocument?, val delayMs: Int)

/** Shares one selection between host SPL, CurrentLyrics and optional plugin outputs. */
class LyricsOutputRouter(
    private val sink: LyricsOutputSink,
    private val isCurrent: (TrackQuery) -> Boolean,
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "spw-lyrics-output").apply { isDaemon = true }
    },
) : AutoCloseable {
    private val lock = Any()
    private var selection: LyricsOutputSelection? = null
    private var revision = 0L
    private var processedRevision = -1L
    private var connectionState: Any? = null
    private var hostSpl: String? = null
    private var closed = false

    init {
        worker.scheduleWithFixedDelay(::reconcileSafely, 500, 500, TimeUnit.MILLISECONDS)
    }

    fun currentSelection(): LyricsOutputSelection? = synchronized(lock) {
        selection
    }

    fun render(query: TrackQuery, document: LyricsDocument, delayMs: Int, encoded: String? = null): String? {
        val expected = LyricsOutputSelection(query, document, delayMs)
        synchronized(lock) {
            if (closed) return null
            select(expected)
            hostSpl?.let { return it }
        }
        val result = SpwLyricsEncoder.playbackSpl(document, delayMs, query.durationMs, encoded)
        return synchronized(lock) {
            if (closed || selection != expected) null
            else result.also { hostSpl = it }
        }
    }

    fun offer(query: TrackQuery, document: LyricsDocument, delayMs: Int) = synchronized(lock) {
        select(LyricsOutputSelection(query, document, delayMs))
    }

    fun setDelay(query: TrackQuery, delayMs: Int) {
        synchronized(lock) {
            val selected = selection ?: return
            if (selected.document != null && sameTrack(selected.query, query)) {
                select(selected.copy(query = query, delayMs = delayMs))
            }
        }
    }

    fun followHost(query: TrackQuery) = synchronized(lock) {
        select(LyricsOutputSelection(query, null, 0))
    }

    /** Called under lock. A null document explicitly follows the host. */
    private fun select(next: LyricsOutputSelection) {
        if (closed || selection == next) return
        selection = next
        revision++
        hostSpl = null
        worker.execute(::reconcileSafely)
    }

    fun withdraw(query: TrackQuery) {
        synchronized(lock) {
            if (closed) return
            selection = null
            hostSpl = null
            revision++
            worker.execute { clearOutputs(query) }
        }
    }

    private fun reconcileSafely() {
        runCatching { reconcile() }
    }

    private fun reconcile() {
        val (selected, expectedRevision) = synchronized(lock) {
            if (closed) return
            (selection ?: return) to revision
        }
        if (!current(selected.query)) {
            clearOutputs(selected.query)
            synchronized(lock) {
                if (revision == expectedRevision) {
                    selection = null
                    hostSpl = null
                    revision++
                }
            }
            return
        }
        val state = runCatching { sink.connectionState(selected.query) }.getOrNull()
        synchronized(lock) {
            if (closed || revision != expectedRevision) return
            if (processedRevision == expectedRevision && connectionState == state) return
        }
        if (selected.query.isExternalPlayback) {
            runCatching { sink.updateExternal(selected.query, selected.document, selected.delayMs) }
                .onFailure { PluginLog.taskFailure("同步播放来源歌词失败", it) }
        }
        if (current(selected.query) && synchronized(lock) { !closed && revision == expectedRevision }) {
            runCatching { sink.updateFooter(selected.query, selected.document) }
        }
        val stillCurrent = current(selected.query)
        synchronized(lock) {
            if (!closed && revision == expectedRevision && stillCurrent) {
                processedRevision = expectedRevision
                connectionState = state
                return
            }
        }
        // Serialized with subsequent updates so a stale result cannot clear a newer submission.
        clearOutputs(selected.query)
    }

    private fun current(query: TrackQuery): Boolean = runCatching { isCurrent(query) }.getOrDefault(false)

    private fun clearOutputs(query: TrackQuery) {
        if (query.isExternalPlayback) runCatching { sink.updateExternal(query, null, 0) }
        runCatching { sink.updateFooter(query, null) }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val previous = selection
            selection = null
            revision++
            worker.execute {
                previous?.let { clearOutputs(it.query) }
                runCatching(sink::close)
            }
            worker.shutdown()
        }
    }

    private fun sameTrack(left: TrackQuery, right: TrackQuery): Boolean =
        if (left.isExternalPlayback || right.isExternalPlayback) left.playbackUri == right.playbackUri &&
            left.playbackSessionId == right.playbackSessionId && left.playbackTrackRevision == right.playbackTrackRevision &&
            left.playbackProvider == right.playbackProvider && left.playbackObjectName == right.playbackObjectName
        else left.path == right.path && (left.trackId.isBlank() || right.trackId.isBlank() || left.trackId == right.trackId)
}

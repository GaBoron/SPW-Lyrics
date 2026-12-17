package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Implementations are called exclusively on the output worker, never in a playback/UI callback. */
interface NativeTtmlReceiver : AutoCloseable {
    /** Null means unavailable; the token changes when the receiver is registered again. */
    fun state(): Any?
    fun submit(query: TrackQuery, rawTtml: String, offsetMs: Long): Boolean
    /** Select the host's active source. Null TTML means the receiver should follow host lyrics. */
    fun select(query: TrackQuery, rawTtml: String?, offsetMs: Long): Boolean =
        rawTtml != null && submit(query, rawTtml, offsetMs)
    fun clear(query: TrackQuery)
    /** A playback provider can accept the complete document without a host lyric reload. */
    fun selectDocument(query: TrackQuery, document: LyricsDocument?, offsetMs: Int): Boolean? = null
    fun updateFooter(query: TrackQuery, document: LyricsDocument?) {}
    override fun close() {}
}

data class LyricsOutputSelection(val query: TrackQuery, val document: LyricsDocument?, val delayMs: Int)

/** One current-song output slot. Native TTML delivery supplements the ordinary SPW lyric timeline. */
class LyricsOutputRouter(
    private val receiver: NativeTtmlReceiver,
    private val isCurrent: (TrackQuery) -> Boolean,
    private val refresh: (TrackQuery) -> Unit,
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "spw-lyrics-output").apply { isDaemon = true }
    },
) : AutoCloseable {
    private enum class Delivery { PENDING, NATIVE, FALLBACK }
    private data class Selection(val query: TrackQuery, val document: LyricsDocument?, val delayMs: Int)

    private val lock = Any()
    private var selection: Selection? = null
    private var delivery = Delivery.PENDING
    private var revision = 0L
    private var processedRevision = -1L
    private var receiverState: Any? = null
    private var hostSpl: String? = null
    private var closed = false

    init {
        worker.scheduleWithFixedDelay(::reconcileSafely, 500, 500, TimeUnit.MILLISECONDS)
    }

    fun currentSelection(): LyricsOutputSelection? = synchronized(lock) {
        if (closed) null else selection?.let { LyricsOutputSelection(it.query, it.document, it.delayMs) }
    }

    fun render(query: TrackQuery, document: LyricsDocument, delayMs: Int, encoded: String? = null): String? {
        val expected = Selection(query, document, delayMs)
        offer(query, document, delayMs)
        synchronized(lock) {
            if (closed || selection != expected) return null
            hostSpl?.let { return it }
        }
        val result = SpwLyricsEncoder.playbackSpl(document, delayMs, query.durationMs, encoded)
        return synchronized(lock) {
            if (closed || selection != expected) null
            else result.also { hostSpl = it }
        }
    }

    /** A newly fetched result can negotiate native output before the host requests its lyrics. */
    fun offer(query: TrackQuery, document: LyricsDocument, delayMs: Int) {
        val expected = Selection(query, document, delayMs)
        synchronized(lock) {
            if (closed) return
            if (selection != expected) {
                selection = expected
                revision++
                val empty = document.isInstrumental || document.lines.isEmpty()
                delivery = if (empty || document.rawTtml == null) Delivery.FALLBACK else Delivery.PENDING
                hostSpl = if (empty) "" else null
                worker.execute(::reconcileSafely)
            }
        }
    }

    fun setDelay(query: TrackQuery, delayMs: Int) {
        val selected = synchronized(lock) { selection?.takeIf { sameTrack(it.query, query) } } ?: return
        selected.document?.let { offer(query, it, delayMs) }
    }

    /** A local/ordinary LRC result must suppress an unrelated native TTML choice as well. */
    fun followHost(query: TrackQuery) {
        synchronized(lock) {
            if (closed) return
            val expected = Selection(query, null, 0)
            if (selection == expected) return
            selection = expected
            hostSpl = null
            delivery = Delivery.FALLBACK
            revision++
            worker.execute(::reconcileSafely)
        }
    }

    /** Explicit handback also invalidates any submit already being parsed by the receiver. */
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
                if (revision == expectedRevision) { selection = null; revision++ }
            }
            return
        }
        val state = runCatching(receiver::state).getOrNull()
        synchronized(lock) {
            if (closed || revision != expectedRevision) return
            if (processedRevision == expectedRevision && receiverState == state) return
        }
        val raw = selected.document?.takeUnless { it.isInstrumental || it.lines.isEmpty() }?.rawTtml
        val accepted = runCatching { receiver.selectDocument(selected.query, selected.document, selected.delayMs) }
            .onFailure { PluginLog.taskFailure("同步播放来源歌词失败", it) }.getOrNull()
            ?: (state != null && runCatching {
                receiver.select(selected.query, raw, if (raw == null) 0 else selected.delayMs.toLong())
            }.onFailure { PluginLog.taskFailure("同步 TTML 失败", it) }.getOrDefault(false))
        if (!accepted) runCatching { receiver.clear(selected.query) }
        if (current(selected.query) && synchronized(lock) { !closed && revision == expectedRevision }) {
            runCatching { receiver.updateFooter(selected.query, selected.document) }
        }
        val stillCurrent = current(selected.query)
        val shouldRefresh = synchronized(lock) {
            if (closed || revision != expectedRevision || !stillCurrent) {
                false
            } else {
                val next = if (accepted && raw != null) Delivery.NATIVE else Delivery.FALLBACK
                PluginLog.detail { "歌词输出 revision=$expectedRevision 路径=$next 接收=$accepted" }
                val changed = delivery != next
                delivery = next
                processedRevision = expectedRevision
                receiverState = state
                changed
            }
        }
        // Submissions and clears share this worker: a superseded result cannot clear a newer submit.
        if (synchronized(lock) { closed || revision != expectedRevision || !stillCurrent }) {
            clearOutputs(selected.query)
        }
        if (shouldRefresh && current(selected.query)) refresh(selected.query)
    }

    private fun current(query: TrackQuery): Boolean = runCatching { isCurrent(query) }.getOrDefault(false)

    private fun clearOutputs(query: TrackQuery) {
        runCatching { receiver.clear(query) }
        runCatching { receiver.updateFooter(query, null) }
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
                runCatching(receiver::close)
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

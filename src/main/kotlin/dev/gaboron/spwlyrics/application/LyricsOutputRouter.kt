package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Each destination has its own serial worker. Null connections are unavailable, exceptions are inconclusive. */
interface LyricsOutputSink : AutoCloseable {
    fun externalConnection(query: TrackQuery): Long?
    fun footerConnection(query: TrackQuery): Long?
    fun footerFields(document: LyricsDocument?): List<Pair<String, String>>
    fun updateExternal(query: TrackQuery, document: LyricsDocument?, offsetMs: Int): Boolean
    fun updateFooter(query: TrackQuery, fields: List<Pair<String, String>>): Boolean
}

data class LyricsOutputSelection(val query: TrackQuery, val document: LyricsDocument?, val delayMs: Int)

/** Shares one selection between host playback, CurrentLyrics and optional plugin outputs. */
class LyricsOutputRouter(
    private val sink: LyricsOutputSink,
    private val isCurrent: (TrackQuery) -> Boolean,
    worker: ScheduledExecutorService? = null,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val lock = Any()
    private var selection: LyricsOutputSelection? = null
    private var hostText: String? = null
    private var closed = false
    private val externalWorker = worker ?: outputWorker("external")
    private val footerWorker = worker ?: outputWorker("footer")
    private val external = Destination(externalWorker, TrackQuery::isExternalPlayback, sink::externalConnection,
        { selected -> selected.document?.let { it to selected.delayMs } },
        { query, value -> sink.updateExternal(query, value?.first, value?.second ?: 0) })
    private val footer = Destination(footerWorker, { true }, sink::footerConnection,
        { selected -> sink.footerFields(selected.document).ifEmpty { null } },
        { query, value -> sink.updateFooter(query, value.orEmpty()) })

    init {
        external.start()
        footer.start()
    }

    fun currentSelection(): LyricsOutputSelection? = synchronized(lock) {
        selection
    }

    fun render(query: TrackQuery, document: LyricsDocument, delayMs: Int, encoded: String? = null): String? {
        val expected = synchronized(lock) {
            if (closed) return null
            select(LyricsOutputSelection(query, document, delayMs))
            hostText?.let { return it }
            selection
        }
        val result = SpwLyricsEncoder.playbackText(document, delayMs, query.durationMs, encoded)
        return synchronized(lock) {
            if (closed || selection !== expected) null
            else result.also { hostText = it }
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
        changed()
    }

    fun withdraw(query: TrackQuery) {
        synchronized(lock) {
            if (closed || !sameTrack(selection?.query ?: return, query)) return
            selection = null
            changed()
        }
    }

    private fun changed() {
        hostText = null
        external.request()
        footer.request()
    }

    private fun current(expected: LyricsOutputSelection): Boolean {
        if (currentSelection() !== expected) return false
        val playing = isCurrent(expected.query)
        synchronized(lock) {
            if (selection !== expected) return false
            if (!playing) {
                selection = null
                changed()
            }
            return playing
        }
    }

    private inner class Destination<T : Any>(
        private val executor: ScheduledExecutorService,
        private val applies: (TrackQuery) -> Boolean,
        private val connection: (TrackQuery) -> Long?,
        private val payload: (LyricsOutputSelection) -> T?,
        private val send: (TrackQuery, T?) -> Boolean,
    ) {
        private var queued = false
        private var observed: LyricsOutputSelection? = null
        private var value: T? = null
        private var generation: Long? = null
        private var delivery = Attempts()
        // An exception can occur after a receiver has accepted a submission.
        private var published: TrackQuery? = null
        private val pendingClears = mutableMapOf<TrackQuery, Attempts>()

        fun start() {
            executor.scheduleWithFixedDelay(::poll, 500, 500, TimeUnit.MILLISECONDS)
        }

        fun request() {
            if (queued) return
            queued = true
            executor.execute {
                synchronized(lock) { queued = false }
                poll()
            }
        }

        private fun poll() {
            // A probe exception must preserve both the selection and the retry budget.
            runCatching {
                val selected = synchronized(lock) { if (closed) return else selection }
                val target = selected?.takeIf { applies(it.query) }
                if (target != null && !current(target)) return
                reconcile(target)
            }
        }

        private fun reconcile(target: LyricsOutputSelection?) {
            if (target !== observed) {
                val next = target?.let(payload)
                if (target == null || observed?.query?.let { sameTrack(it, target.query) } != true || next != value) {
                    delivery = Attempts()
                }
                observed = target
                value = next
            }
            published?.let { old ->
                if (target == null || !sameTrack(old, target.query)) {
                    pendingClears[old] = Attempts()
                    published = null
                }
            }
            pendingClears.entries.removeIf { (old, attempts) ->
                // A returning track supersedes any queued cleanup for that identity.
                (target != null && sameTrack(old, target.query)) || attempts.trySend { send(old, null) }
            }
            if (target == null) return
            val connected = connection(target.query)
            if (connected != generation) {
                generation = connected
                delivery = Attempts()
            }
            if (connected == null || !delivery.ready() || !current(target)) return
            delivery.trySend {
                if (value != null) published = target.query
                send(target.query, value).also { if (it && value == null) published = null }
            }
        }

        fun finish() {
            executor.execute {
                published?.let { pendingClears.putIfAbsent(it, Attempts()) }
                for (query in pendingClears.keys) {
                    if (Thread.currentThread().isInterrupted) break
                    if (!runCatching { send(query, null) }.getOrDefault(false)) {
                        runCatching { send(query, null) }
                    }
                }
            }
        }
    }

    private inner class Attempts {
        private var failures = 0
        private var retryAt = 0L
        private var accepted = false

        fun ready() = !accepted && failures < 4 && (failures == 0 || nanoTime() - retryAt >= 0)

        fun trySend(action: () -> Boolean): Boolean {
            if (ready()) {
                accepted = runCatching(action)
                    .onFailure { PluginLog.taskFailure("同步歌词输出失败", it) }
                    .getOrDefault(false)
                if (!accepted) {
                    retryAt = nanoTime() + TimeUnit.MILLISECONDS.toNanos(500L shl failures)
                    failures++
                }
            }
            return accepted || failures >= 4
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            selection = null
            hostText = null
            external.finish()
            footer.finish()
        }
        // Drain before a reloaded instance can submit for the same track.
        val workers = setOf(externalWorker, footerWorker)
        workers.forEach { it.shutdown() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        try {
            for (executor in workers) executor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            workers.filterNot { it.isTerminated }.forEach { it.shutdownNow() }
            runCatching(sink::close)
        }
    }

    private fun outputWorker(name: String) = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "spw-lyrics-$name").apply { isDaemon = true }
    }

    private fun sameTrack(left: TrackQuery, right: TrackQuery): Boolean =
        if (left.isExternalPlayback || right.isExternalPlayback) left.playbackUri == right.playbackUri &&
            left.playbackSessionId == right.playbackSessionId && left.playbackTrackRevision == right.playbackTrackRevision &&
            left.playbackProvider == right.playbackProvider && left.playbackObjectName == right.playbackObjectName
        else left.path == right.path && (left.trackId.isBlank() || right.trackId.isBlank() || left.trackId == right.trackId)
}

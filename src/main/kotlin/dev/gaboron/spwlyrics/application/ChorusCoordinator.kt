package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.storage.ChorusCache
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Coordinates non-blocking background chorus resolution and independent metadata caching.
 * Read paths ([getCached]) never start network requests or block playback threads.
 */
class ChorusCoordinator(
    private val cache: ChorusCache,
    private val resolver: ChorusResolver,
    private val onResolved: (TrackQuery, TrackChorus) -> Unit = { _, _ -> },
    private val executor: ExecutorService = Executors.newFixedThreadPool(2) { task ->
        Thread(task, "spw-lyrics-chorus").apply { isDaemon = true }
    },
    retrySeconds: Long = DEFAULT_RETRY_SECONDS,
) : AutoCloseable {
    private val attemptGate = BackgroundAttemptGate(retrySeconds)
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val triedNeteaseCandidate = ConcurrentHashMap<String, String>()
    @Volatile private var closed = false

    fun getCached(query: TrackQuery): TrackChorus? =
        if (closed) null else cache.getChorus(query)

    fun resolveOnline(query: TrackQuery, matchedCandidate: LyricsCandidate? = null): TrackChorus? {
        if (closed) return null
        cache.getChorus(query)?.takeIf { it.source != LyricsSource.LOCAL }?.let { return it }
        val resolved = resolver.resolve(query, matchedCandidate, includeLocalTag = false) ?: return null
        if (!closed && cache.getChorus(query) == null) {
            cache.putChorus(query, resolved)
            onResolved(query, resolved)
        }
        return resolved
    }

    fun fetchCandidateChorus(candidate: LyricsCandidate, trackDurationMs: Long? = null): TrackChorus? =
        if (closed) null else resolver.fetchCandidateChorus(candidate, trackDurationMs)

    fun syncSavedLocal(query: TrackQuery, chorus: TrackChorus?) {
        if (closed) return
        if (chorus != null) {
            cache.putChorus(query, chorus)
            onResolved(query, chorus)
        } else {
            cache.removeChorus(query)
        }
    }

    fun ensure(query: TrackQuery, matchedCandidate: LyricsCandidate? = null): Future<*>? {
        if (closed) return null
        if (cache.getChorus(query) != null) return null
        val key = query.key
        val neteaseHintId = matchedCandidate?.takeIf { it.source == LyricsSource.NETEASE }?.remoteId
        val forceForNewHint = neteaseHintId != null && triedNeteaseCandidate.put(key, neteaseHintId) != neteaseHintId
        if (!attemptGate.allow(key, force = forceForNewHint)) return null
        if (!inFlight.add(key)) return null
        return try {
            executor.submit {
                try {
                    if (closed || cache.getChorus(query) != null) return@submit
                    val resolved = resolver.resolve(query, matchedCandidate) ?: return@submit
                    if (closed) return@submit
                    cache.putChorus(query, resolved)
                    PluginLog.detail { "已缓存副歌时间 ${resolved.startMs}..${resolved.endMs}ms (${resolved.source})" }
                    onResolved(query, resolved)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (failure: Exception) {
                    if (!closed) PluginLog.taskFailure("后台获取副歌时间失败", failure)
                } finally {
                    inFlight.remove(key)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            inFlight.remove(key)
            null
        }
    }

    override fun close() {
        closed = true
        executor.shutdownNow()
        inFlight.clear()
        triedNeteaseCandidate.clear()
    }

    private companion object {
        const val DEFAULT_RETRY_SECONDS = 300L
    }
}

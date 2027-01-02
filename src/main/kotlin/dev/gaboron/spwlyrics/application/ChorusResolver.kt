package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.provider.NeteaseMusicProvider
import dev.gaboron.spwlyrics.storage.EmbeddedChorusTags
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Resolves optional song chorus timestamps from local embedded tags or NetEase Cloud Music
 * while enforcing strict version matching against the local/playing track via [MatchEngine].
 */
class ChorusResolver(
    private val netease: NeteaseMusicProvider,
    private val prepareQuery: (TrackQuery) -> TrackQuery = { it },
    private val searchBudgetMillis: Long = DEFAULT_SEARCH_BUDGET_MILLIS,
    private val readLocalTag: (Path) -> TrackChorus? = EmbeddedChorusTags::readFromFile,
) {
    fun resolve(
        query: TrackQuery,
        matchedCandidate: LyricsCandidate? = null,
        includeLocalTag: Boolean = true,
    ): TrackChorus? {
        val prepared = prepareQuery(query)
        val durationMs = prepared.durationMs

        // Priority 0: embedded CHORUS tag in local audio file.
        if (includeLocalTag && !prepared.isExternalPlayback && prepared.path.isNotBlank()) {
            runCatching { Path.of(prepared.path) }.getOrNull()?.let(readLocalTag)?.let { embedded ->
                validate(embedded, durationMs)?.let { return it }
            }
        }

        // Fast path 1: explicit NetEase song ID on the track query.
        extractNeteaseId(prepared.externalIds)?.let { id ->
            fetchValidChorus(id, durationMs)?.let { return it }
        }

        // Fast path 2: already-matched NetEase lyrics candidate (unless duration conflicts).
        if (matchedCandidate?.source == LyricsSource.NETEASE && isDurationCompatible(durationMs, matchedCandidate.durationMs)) {
            fetchValidChorus(matchedCandidate.remoteId, durationMs)?.let { return it }
        }

        if (prepared.title.isBlank() ||
            (prepared.artists.isEmpty() && prepared.album.isBlank() && prepared.externalIds.isEmpty())
        ) {
            return null
        }

        // General path: search NetEase and require a reliable MatchEngine decision.
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(searchBudgetMillis)
        val candidates = linkedMapOf<String, LyricsCandidate>()
        for (keywords in netease.automaticSearchQueries(prepared)) {
            if (System.nanoTime() >= deadlineNanos || Thread.currentThread().isInterrupted) return null
            val batch = try {
                netease.search(prepared, keywords)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (failure: Exception) {
                PluginLog.taskFailure("副歌匹配搜索网易云失败", failure)
                emptyList()
            }
            batch.forEach { candidates.putIfAbsent(it.remoteId, it) }
            val decision = MatchEngine.decide(prepared, candidates.values.toList())
            val shortlist = MatchEngine.alternatives(decision).take(MAX_CHORUS_CANDIDATES)
            if (shortlist.isEmpty()) continue

            val fetched = try {
                netease.fetchChorusBatch(shortlist.map { it.candidate.remoteId })
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (failure: Exception) {
                PluginLog.taskFailure("获取网易云副歌时间失败", failure)
                emptyMap()
            }
            for (score in shortlist) {
                val raw = fetched[score.candidate.remoteId] ?: continue
                validate(raw, durationMs)?.let { return it }
            }
            // A reliable NetEase recording match was found, but NetEase has no chorus data for it.
            return null
        }
        return null
    }

    fun fetchCandidateChorus(candidate: LyricsCandidate, trackDurationMs: Long? = null): TrackChorus? {
        if (candidate.source != LyricsSource.NETEASE) return null
        return fetchValidChorus(candidate.remoteId, trackDurationMs ?: candidate.durationMs)
    }

    private fun fetchValidChorus(remoteId: String, trackDurationMs: Long?): TrackChorus? {
        val raw = try {
            netease.fetchChorus(remoteId)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (failure: Exception) {
            PluginLog.taskFailure("获取网易云副歌时间失败", failure)
            return null
        } ?: return null
        return validate(raw, trackDurationMs)
    }

    companion object {
        private const val DEFAULT_SEARCH_BUDGET_MILLIS = 8_000L
        private const val MAX_CHORUS_CANDIDATES = 3
        private const val MAX_DURATION_DIFF_MS = 5_000L
        private val NETEASE_ID_KEYS = setOf("ncmmusicid", "neteaseid", "neteasemusicid")

        internal fun extractNeteaseId(externalIds: Map<String, String>): String? =
            externalIds.entries.firstOrNull { it.key.lowercase() in NETEASE_ID_KEYS }
                ?.value?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.toString()

        internal fun isDurationCompatible(localMs: Long?, remoteMs: Long?): Boolean {
            if (localMs == null || remoteMs == null || localMs <= 0L || remoteMs <= 0L) return true
            return abs(localMs - remoteMs) <= MAX_DURATION_DIFF_MS
        }

        internal fun validate(chorus: TrackChorus, trackDurationMs: Long?): TrackChorus? {
            if (chorus.startMs < 0L || chorus.endMs <= chorus.startMs) return null
            if (trackDurationMs != null && trackDurationMs > 0L) {
                if (chorus.startMs >= trackDurationMs) return null
                if (chorus.endMs > trackDurationMs + MAX_DURATION_DIFF_MS) return null
                val clampedEnd = minOf(chorus.endMs, trackDurationMs)
                if (clampedEnd <= chorus.startMs) return null
                return if (clampedEnd == chorus.endMs) chorus else chorus.copy(endMs = clampedEnd)
            }
            return chorus
        }
    }
}

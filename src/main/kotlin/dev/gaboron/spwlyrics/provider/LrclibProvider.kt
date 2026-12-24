package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.codec.LyricsfileCodec
import dev.gaboron.spwlyrics.codec.OnlineLyricsDecoder
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.TrackQuery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

/**
 * LRCLIB client supporting Lyricsfile 1.0 word-level synchronization as well as synced LRC and plain text.
 * Full word-synced results are parsed as [LyricsQuality.KARAOKE_SYNCED] and naturally outrank line-synced results.
 * Enforces polite spacing, short search caching, and HTTP 429/503 Retry-After cooldown backoff.
 */
class LrclibProvider(
    private val http: ProviderHttp,
    private val appVersion: String = "5.0.1",
    private val minIntervalMillis: Long = MIN_INTERVAL_MILLIS,
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val retryBudgetMillis: Long = RETRY_BUDGET_MILLIS,
    private val nowNanos: () -> Long = System::nanoTime,
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
) : LyricsProvider {
    override val source = LyricsSource.LRCLIB
    private val headers = mapOf(
        "User-Agent" to "SPW-Lyrics/$appVersion (https://github.com/GaBoron/SPW-Lyrics; gaboron081@gmail.com)",
        "Accept" to "application/json",
    )
    private val searchCache = object : LinkedHashMap<String, CacheEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > SEARCH_CACHE_MAX_ENTRIES
    }
    private var nextRequestAtNanos = 0L
    private var hasScheduledRequest = false
    private var cooldownStatusCode: Int? = null
    private var cooldownUntilNanos = 0L

    private data class CacheEntry(val candidates: List<LyricsCandidate>, val expiresAtNanos: Long)

    override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> =
        searchInternal(keywords, limit, onStatus = null)

    override fun searchManual(
        query: TrackQuery,
        keywords: String,
        limit: Int,
        onStatus: (ProviderSearchStatus) -> Unit,
    ): List<LyricsCandidate> {
        val candidates = searchInternal(keywords, limit, onStatus)
        onStatus(
            ProviderSearchStatus(
                source,
                ProviderSearchPhase.AVAILABLE,
                if (candidates.isEmpty()) "请求成功，没有匹配候选。" else "请求成功，找到 ${candidates.size} 个候选。",
            ),
        )
        return candidates
    }

    private fun searchInternal(
        keywords: String,
        limit: Int,
        onStatus: ((ProviderSearchStatus) -> Unit)?,
    ): List<LyricsCandidate> {
        val normalized = keywords.trim()
        if (normalized.isEmpty() || limit <= 0) return emptyList()
        val cacheKey = normalized.lowercase()
        synchronized(searchCache) {
            searchCache[cacheKey]?.takeIf { it.expiresAtNanos - nowNanos() > 0L }?.let {
                return it.candidates.take(limit)
            }
        }
        val url = "$BASE_URL/api/v2/search?q=${ProviderHttpClient.encode(normalized)}"
        val response = get(url) { statusCode, nextAttempt, totalAttempts ->
            val reason = if (statusCode == 429) "请求受限" else "服务繁忙"
            onStatus?.invoke(
                ProviderSearchStatus(
                    source,
                    ProviderSearchPhase.SEARCHING,
                    "$reason（HTTP $statusCode），正在退避重试（$nextAttempt/$totalAttempts）…",
                ),
            )
        }
        val array = providerJson.parseToJsonElement(response) as? JsonArray
            ?: error("LRCLIB 搜索响应格式无效")
        val candidates = array.mapNotNull { it.asObject() }
            .mapNotNull(::toCandidate)
            .distinctBy { it.remoteId }
        synchronized(searchCache) {
            searchCache[cacheKey] = CacheEntry(
                candidates,
                nowNanos() + TimeUnit.MILLISECONDS.toNanos(SEARCH_CACHE_TTL_MILLIS),
            )
        }
        return candidates.take(limit)
    }

    override fun fetch(candidate: LyricsCandidate): LyricsDocument? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("LRCLIB request cancelled")
        val id = candidate.remoteId.toLongOrNull() ?: return null
        val response = get("$BASE_URL/api/get/$id", onRetry = null)
        val item = providerJson.parseToJsonElement(response) as? JsonObject ?: return null
        val document = decodeRecord(item) ?: return null
        return LyricsContentFilter.clean(document, candidate)
    }

    @Synchronized
    private fun get(
        url: String,
        onRetry: ((statusCode: Int, nextAttempt: Int, totalAttempts: Int) -> Unit)?,
    ): String {
        val startedNanos = nowNanos()
        val deadlineNanos = startedNanos + TimeUnit.MILLISECONDS.toNanos(retryBudgetMillis)
        val totalAttempts = maxAttempts.coerceAtLeast(1)
        val minIntervalNanos = TimeUnit.MILLISECONDS.toNanos(minIntervalMillis.coerceAtLeast(0L))
        val minRequestWindowNanos = TimeUnit.MILLISECONDS.toNanos(MIN_REQUEST_WINDOW_MILLIS)

        var attempt = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("LRCLIB request cancelled")
            val now = nowNanos()
            val cooldownCode = cooldownStatusCode
            if (cooldownCode != null && cooldownUntilNanos - now > 0L) {
                val waitNanos = cooldownUntilNanos - now
                if (deadlineNanos - (now + waitNanos) < minRequestWindowNanos) {
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(waitNanos).coerceAtLeast(1L)
                    throw ProviderHttpStatusException(cooldownCode, remainingMs)
                }
            }
            if (hasScheduledRequest) {
                val waitNanos = nextRequestAtNanos - now
                if (waitNanos > 0L) {
                    if (deadlineNanos - (now + waitNanos) < minRequestWindowNanos && attempt > 0) {
                        throw ProviderHttpStatusException(
                            cooldownStatusCode ?: 429,
                            TimeUnit.NANOSECONDS.toMillis(waitNanos).coerceAtLeast(1L),
                        )
                    }
                    sleepMillis(nanosToCeilMillis(waitNanos))
                }
            }

            if (Thread.currentThread().isInterrupted) throw InterruptedException("LRCLIB request cancelled")
            attempt++
            try {
                val body = http.get(url, headers)
                val completedAt = nowNanos()
                nextRequestAtNanos = completedAt + minIntervalNanos
                hasScheduledRequest = true
                cooldownStatusCode = null
                cooldownUntilNanos = 0L
                return body
            } catch (failure: Throwable) {
                if (failure is InterruptedException || Thread.currentThread().isInterrupted) throw failure
                val statusFailure = findHttpStatusException(failure)
                val completedAt = nowNanos()
                val retryable = statusFailure != null && statusFailure.statusCode in RETRYABLE_STATUS_CODES
                if (!retryable) {
                    nextRequestAtNanos = completedAt + minIntervalNanos
                    hasScheduledRequest = true
                    throw failure
                }

                // Honor Retry-After; otherwise apply exponential backoff while clamping extreme hints.
                val fallbackDelayMs = BASE_BACKOFF_MILLIS * (1L shl (attempt - 1).coerceAtMost(6))
                val requestedDelayMs = (statusFailure.retryAfterMillis ?: fallbackDelayMs)
                    .coerceIn(minIntervalMillis.coerceAtLeast(0L), MAX_COOLDOWN_MILLIS)
                val delayNanos = TimeUnit.MILLISECONDS.toNanos(requestedDelayMs)
                nextRequestAtNanos = completedAt + delayNanos
                hasScheduledRequest = true
                cooldownStatusCode = statusFailure.statusCode
                cooldownUntilNanos = nextRequestAtNanos

                val canRetry = attempt < totalAttempts &&
                    deadlineNanos - nextRequestAtNanos >= minRequestWindowNanos
                if (!canRetry) throw failure
                onRetry?.invoke(statusFailure.statusCode, attempt + 1, totalAttempts)
            }
        }
    }

    private fun toCandidate(item: JsonObject): LyricsCandidate? {
        val id = item.long("id")?.toString() ?: return null
        val title = (item.string("trackName") ?: item.string("name"))?.takeIf(String::isNotBlank) ?: return null
        val artist = item.string("artistName").orEmpty()
        val durationMs = (item["duration"] as? JsonPrimitive)?.doubleOrNull
            ?.takeIf { it.isFinite() && it > 0 && it < 86_400 }
            ?.let { (it * 1_000.0).roundToLong() }
        val hasWordSync = (item["hasWordSync"] as? JsonPrimitive)?.booleanOrNull == true
        val hasSynced = (item["hasSyncedLyrics"] as? JsonPrimitive)?.booleanOrNull == true ||
            !item.string("syncedLyrics").isNullOrBlank()
        val qualityHint = when {
            hasWordSync -> LyricsQuality.KARAOKE_SYNCED
            hasSynced -> LyricsQuality.LINE_SYNCED
            else -> LyricsQuality.PLAIN
        }
        return LyricsCandidate(
            source = source,
            remoteId = id,
            title = title,
            artists = TrackQuery.splitArtists(artist),
            album = item.string("albumName").orEmpty(),
            durationMs = durationMs,
            qualityHint = qualityHint,
            metadata = CandidateMetadata.fields("source" to "LRCLIB", "source_url" to "$BASE_URL/api/get/$id"),
        )
    }

    private fun decodeRecord(item: JsonObject): LyricsDocument? {
        val lyricsfile = item.string("lyricsfile")?.takeIf(String::isNotBlank)
        val fromLyricsfile = lyricsfile?.let { LyricsfileCodec.parse(it, source) }
        if (fromLyricsfile != null && fromLyricsfile.quality == LyricsQuality.KARAOKE_SYNCED) {
            return fromLyricsfile
        }
        val synced = item.string("syncedLyrics")?.takeIf(String::isNotBlank)
            ?.let { runCatching { OnlineLyricsDecoder.parse(it, source) }.getOrNull() }
        if (synced != null && synced.quality.rank >= (fromLyricsfile?.quality?.rank ?: -1)) {
            return synced
        }
        if (fromLyricsfile != null) return fromLyricsfile
        if ((item["instrumental"] as? JsonPrimitive)?.booleanOrNull == true) {
            return LyricsDocument(source, LyricsFormat.PLAIN, listOf(LyricLine(text = "纯音乐，请欣赏")))
        }
        val plain = item.string("plainLyrics")?.takeIf(String::isNotBlank) ?: return null
        val plainLines = plain.replace("\r\n", "\n").replace('\r', '\n')
            .lineSequence()
            .map(String::trimEnd)
            .filter(String::isNotBlank)
            .map { LyricLine(text = it) }
            .toList()
        return plainLines.takeIf { it.isNotEmpty() }?.let { LyricsDocument(source, LyricsFormat.PLAIN, it) }
    }

    companion object {
        const val BASE_URL = "https://lrclib.net"
        private const val MIN_INTERVAL_MILLIS = 300L
        private const val BASE_BACKOFF_MILLIS = 1_000L
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_BUDGET_MILLIS = 6_000L
        private const val MIN_REQUEST_WINDOW_MILLIS = 500L
        private const val MAX_COOLDOWN_MILLIS = 120_000L
        private const val SEARCH_CACHE_MAX_ENTRIES = 64
        private const val SEARCH_CACHE_TTL_MILLIS = 300_000L
        private val RETRYABLE_STATUS_CODES = setOf(429, 503)

        private fun findHttpStatusException(error: Throwable): ProviderHttpStatusException? =
            generateSequence(error) { it.cause }.take(12).filterIsInstance<ProviderHttpStatusException>().firstOrNull()

        private fun nanosToCeilMillis(nanos: Long): Long =
            ((nanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)
    }
}

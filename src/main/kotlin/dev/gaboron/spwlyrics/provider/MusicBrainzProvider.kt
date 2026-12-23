package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.domain.*
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.TimeUnit

/** Recording/release/work IDs remain distinct; this source supplies metadata, not lyrics. */
class MusicBrainzProvider(
    private val http: ProviderHttp,
    appVersion: String = "unknown",
    private val minIntervalMillis: Long = MIN_INTERVAL_MILLIS,
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val retryBudgetMillis: Long = RETRY_BUDGET_MILLIS,
    private val nowNanos: () -> Long = System::nanoTime,
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
) : LyricsProvider {
    override val source = LyricsSource.MUSICBRAINZ
    private val userAgent = "SPW-Lyrics/${sanitizeHeaderToken(appVersion)} (https://github.com/GaBoron/SPW-Lyrics)"
    private val details = MetadataEnrichment()
    private val searchCache = object : LinkedHashMap<String, CacheEntry>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > SEARCH_CACHE_MAX_ENTRIES
    }
    private var nextRequestAtNanos = 0L
    private var hasScheduledRequest = false
    private var cooldownStatusCode: Int? = null
    private var cooldownUntilNanos = 0L

    private data class CacheEntry(val candidates: List<LyricsCandidate>, val expiresAtNanos: Long)

    @Synchronized
    private fun get(
        path: String,
        onRetry: ((statusCode: Int, attempt: Int, maxAttempts: Int) -> Unit)? = null,
    ): JsonObject {
        val startedNanos = nowNanos()
        val deadlineNanos = startedNanos + TimeUnit.MILLISECONDS.toNanos(retryBudgetMillis)
        val totalAttempts = maxAttempts.coerceAtLeast(1)
        val minIntervalNanos = TimeUnit.MILLISECONDS.toNanos(minIntervalMillis.coerceAtLeast(0L))
        val minRequestWindowNanos = TimeUnit.MILLISECONDS.toNanos(MIN_REQUEST_WINDOW_MILLIS)

        var attempt = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("MusicBrainz request cancelled")
            val now = nowNanos()
            val cooldownCode = cooldownStatusCode
            if (cooldownCode != null && cooldownUntilNanos - now > 0L) {
                val waitNanos = cooldownUntilNanos - now
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(waitNanos).coerceAtLeast(1L)
                if (deadlineNanos - (now + waitNanos) < minRequestWindowNanos) {
                    throw ProviderHttpStatusException(cooldownCode, remainingMs)
                }
            }
            if (hasScheduledRequest) {
                val waitNanos = nextRequestAtNanos - now
                if (waitNanos > 0L) {
                    if (deadlineNanos - (now + waitNanos) < minRequestWindowNanos && attempt > 0) {
                        throw ProviderHttpStatusException(cooldownStatusCode ?: 503, TimeUnit.NANOSECONDS.toMillis(waitNanos))
                    }
                    sleepMillis(nanosToCeilMillis(waitNanos))
                }
            }

            if (Thread.currentThread().isInterrupted) throw InterruptedException("MusicBrainz request cancelled")
            attempt++
            try {
                val body = http.get(
                    "https://musicbrainz.org/ws/2/$path",
                    mapOf("Accept" to "application/json", "User-Agent" to userAgent),
                )
                val completedAt = nowNanos()
                nextRequestAtNanos = completedAt + minIntervalNanos
                hasScheduledRequest = true
                cooldownStatusCode = null
                cooldownUntilNanos = 0L
                return providerJson.parseToJsonElement(body) as JsonObject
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

                // Honor Retry-After while keeping at least the baseline 1 req/s MusicBrainz interval.
                val requestedDelayMs = (statusFailure.retryAfterMillis ?: minIntervalMillis)
                    .coerceIn(minIntervalMillis, MAX_COOLDOWN_MILLIS)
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
        val clampedLimit = limit.coerceIn(1, 25)
        val phrase = keywords.replace("\\", "\\\\").replace("\"", "\\\"")
        val cacheKey = "$clampedLimit\u0000$phrase"
        synchronized(searchCache) {
            searchCache[cacheKey]?.takeIf { it.expiresAtNanos - nowNanos() > 0L }?.let { return it.candidates }
        }
        val root = get("recording/?fmt=json&limit=$clampedLimit&query=${ProviderHttpClient.encode(phrase)}") { statusCode, nextAttempt, totalAttempts ->
            val reason = if (statusCode == 429) "请求受限" else "服务繁忙"
            onStatus?.invoke(
                ProviderSearchStatus(
                    source,
                    ProviderSearchPhase.SEARCHING,
                    "$reason（HTTP $statusCode），正在重试（$nextAttempt/$totalAttempts）…",
                ),
            )
        }
        val candidates = checkNotNull(root.array("recordings")) { "MusicBrainz 搜索结果缺失" }.mapNotNull { it.asObject() }.mapNotNull { recording ->
            val id = recording.string("id") ?: return@mapNotNull null
            val release = recording.array("releases")?.firstOrNull()?.asObject()
            val medium = release?.array("media")?.firstOrNull()?.asObject()
            val track = medium?.array("track")?.firstOrNull()?.asObject()
            LyricsCandidate(source, id, recording.string("title").orEmpty(), credits(recording), release?.string("title").orEmpty(), recording.long("length"),
                context = mapOf("releaseId" to release?.string("id").orEmpty()),
                metadata = CandidateMetadata.fields("date" to (release?.string("date") ?: recording.string("first-release-date")),
                    "track_number" to track?.string("number"), "disc_number" to medium?.long("position")?.toString(),
                    "cover_url" to release?.string("id")?.takeIf { it.matches(Regex("[a-fA-F0-9-]{36}")) }
                        ?.let { "https://coverartarchive.org/release/$it/front-500" }) + mapOf("album_artist" to release?.let(::credits).orEmpty()))
        }.filter { it.title.isNotBlank() }.take(limit)
        synchronized(searchCache) {
            searchCache[cacheKey] = CacheEntry(candidates, nowNanos() + TimeUnit.MILLISECONDS.toNanos(SEARCH_CACHE_TTL_MILLIS))
        }
        return candidates
    }

    private fun credits(item: JsonObject): List<String> = item.array("artist-credit").orEmpty().mapNotNull {
        it.asObject()?.let { credit -> credit.string("name") ?: credit.obj("artist")?.string("name") }
    }.distinct()

    override fun fetch(candidate: LyricsCandidate): LyricsDocument? = null

    override fun metadata(candidate: LyricsCandidate): LyricsCandidate = details.apply(candidate) {
        val recording = get("recording/${ProviderHttpClient.encode(candidate.remoteId)}?fmt=json&inc=work-rels+genres")
        check(recording.string("id") == candidate.remoteId) { "MusicBrainz 录音 ID 不匹配" }
        val fields = mutableMapOf("genre" to CandidateMetadata.names(recording.array("genres")))
        val workId = recording.array("relations").orEmpty().mapNotNull { it.asObject()?.obj("work")?.string("id") }.firstOrNull()
        if (workId != null) {
            val work = get("work/${ProviderHttpClient.encode(workId)}?fmt=json&inc=artist-rels")
            check(work.string("id") == workId) { "MusicBrainz 作品 ID 不匹配" }
            val roles = work.array("relations").orEmpty().mapNotNull { it.asObject() }
            fields["composer"] = roles.filter { it.string("type") in listOf("composer", "writer") }.mapNotNull { it.obj("artist")?.string("name") }.distinct()
            fields["lyricist"] = roles.filter { it.string("type") in listOf("lyricist", "writer") }.mapNotNull { it.obj("artist")?.string("name") }.distinct()
        }
        fields
    }

    private companion object {
        const val MIN_INTERVAL_MILLIS = 1_100L
        const val MAX_ATTEMPTS = 4
        const val RETRY_BUDGET_MILLIS = 5_200L
        const val MIN_REQUEST_WINDOW_MILLIS = 500L
        const val MAX_COOLDOWN_MILLIS = 60_000L
        const val SEARCH_CACHE_MAX_ENTRIES = 64
        const val SEARCH_CACHE_TTL_MILLIS = 300_000L
        val RETRYABLE_STATUS_CODES = setOf(429, 503)

        fun sanitizeHeaderToken(raw: String): String =
            raw.trim().replace(Regex("[^0-9A-Za-z._+-]"), "").ifEmpty { "unknown" }

        fun findHttpStatusException(error: Throwable): ProviderHttpStatusException? =
            generateSequence(error) { it.cause }.take(12).filterIsInstance<ProviderHttpStatusException>().firstOrNull()

        fun nanosToCeilMillis(nanos: Long): Long =
            ((nanos + 999_999L) / 1_000_000L).coerceAtLeast(1L)
    }
}

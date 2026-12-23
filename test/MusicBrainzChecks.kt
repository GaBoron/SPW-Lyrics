package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.provider.MusicBrainzProvider
import dev.gaboron.spwlyrics.provider.ProviderHttp
import dev.gaboron.spwlyrics.provider.ProviderHttpStatusException
import dev.gaboron.spwlyrics.provider.ProviderSearchFailure
import dev.gaboron.spwlyrics.provider.parseRetryAfterMillis
import java.time.Instant
import java.util.concurrent.TimeUnit

internal object MusicBrainzChecks {
    private val query = TrackQuery("Hello", listOf("Artist"), "Album")
    private const val OK_RESPONSE = """{"recordings":[{"id":"11111111-1111-1111-1111-111111111111","title":"Hello","length":180000,"artist-credit":[{"name":"Artist"}],"releases":[{"id":"22222222-2222-2222-2222-222222222222","title":"Album","date":"2020"}]}]}"""

    fun run() {
        parsesRetryAfterHeaders()
        formatsAndSanitizesUserAgent()
        retriesTransient503AndReportsProgress()
        exhausted503FailsWithoutCachingAndFormatsMessage()
        honorsLongCooldownWithoutBlockingOrHittingNetwork()
        doesNotRetryNonTransientHttpErrors()
        cachesSuccessfulSearchesUntilTtlExpires()
        retriesWrappedHttpStatusExceptions()
        stopsImmediatelyWhenInterrupted()
    }

    private fun parsesRetryAfterHeaders() {
        val now = Instant.parse("2026-12-23T05:18:30Z").toEpochMilli()
        check(parseRetryAfterMillis("1", now) == 1_000L)
        check(parseRetryAfterMillis(" 0 ", now) == 0L)
        check(parseRetryAfterMillis("-5", now) == null)
        check(parseRetryAfterMillis("invalid", now) == null)
        check(parseRetryAfterMillis(null, now) == null)
        check(parseRetryAfterMillis("9999999999999999999", now) == Long.MAX_VALUE)
        check(parseRetryAfterMillis("Wed, 23 Dec 2026 05:18:33 GMT", now) == 3_000L)
        check(parseRetryAfterMillis("Wed, 23 Dec 2026 05:18:20 GMT", now) == 0L)
    }

    private fun formatsAndSanitizesUserAgent() {
        val agents = mutableListOf<String>()
        val http = fakeHttp { _, headers ->
            agents += headers.getValue("User-Agent")
            OK_RESPONSE
        }
        MusicBrainzProvider(http, appVersion = "4.5.0\r\nInjected").search(query, "Hello", 8)
        MusicBrainzProvider(http, appVersion = "   ").search(query, "Hello", 8)
        check(agents == listOf(
            "SPW-Lyrics/4.5.0Injected (https://github.com/GaBoron/SPW-Lyrics)",
            "SPW-Lyrics/unknown (https://github.com/GaBoron/SPW-Lyrics)",
        ))
    }

    private fun retriesTransient503AndReportsProgress() {
        var nowMs = 1_000L
        val sleeps = mutableListOf<Long>()
        val statuses = mutableListOf<ProviderSearchStatus>()
        var attempts = 0
        val provider = MusicBrainzProvider(
            http = fakeHttp { _, _ ->
                attempts++
                nowMs += 350L
                if (attempts <= 2) {
                    throw ProviderHttpStatusException(503, retryAfterMillis = 1_000L)
                }
                OK_RESPONSE
            },
            appVersion = "4.5.0",
            nowNanos = { TimeUnit.MILLISECONDS.toNanos(nowMs) },
            sleepMillis = { ms ->
                sleeps += ms
                nowMs += ms
            },
        )
        val candidates = provider.searchManual(query, "Hello", 8) { statuses += it }
        check(attempts == 3)
        check(candidates.single().title == "Hello")
        // Baseline 1100ms spacing applies even when Retry-After is 1000ms.
        check(sleeps == listOf(1_100L, 1_100L))
        check(statuses.map { it.phase } == listOf(
            ProviderSearchPhase.SEARCHING,
            ProviderSearchPhase.SEARCHING,
            ProviderSearchPhase.AVAILABLE,
        ))
        check("503" in statuses[0].detail && "2/4" in statuses[0].detail)
        check("3/4" in statuses[1].detail)
    }

    private fun exhausted503FailsWithoutCachingAndFormatsMessage() {
        var nowMs = 0L
        var calls = 0
        val provider = MusicBrainzProvider(
            http = fakeHttp { _, _ ->
                calls++
                nowMs += 400L
                throw ProviderHttpStatusException(503, retryAfterMillis = 1_000L)
            },
            appVersion = "4.5.0",
            nowNanos = { TimeUnit.MILLISECONDS.toNanos(nowMs) },
            sleepMillis = { ms -> nowMs += ms },
        )
        val firstFailure = runCatching { provider.search(query, "Hello", 8) }.exceptionOrNull()
        check(firstFailure is ProviderHttpStatusException && firstFailure.statusCode == 503)
        check(calls == 4)
        val uiStatus = ProviderSearchFailure.status(LyricsSource.MUSICBRAINZ, firstFailure)
        check(uiStatus.phase == ProviderSearchPhase.FAILED)
        check(uiStatus.detail == "服务繁忙（HTTP 503），请稍后重试。")

        // Failed search must not be cached; after cooldown expires it queries again.
        nowMs += 2_000L
        val secondFailure = runCatching { provider.search(query, "Hello", 8) }.exceptionOrNull()
        check(secondFailure is ProviderHttpStatusException && secondFailure.statusCode == 503)
        check(calls == 8)
    }

    private fun honorsLongCooldownWithoutBlockingOrHittingNetwork() {
        var nowMs = 0L
        val sleeps = mutableListOf<Long>()
        var calls = 0
        val provider = MusicBrainzProvider(
            http = fakeHttp { _, _ ->
                calls++
                throw ProviderHttpStatusException(429, retryAfterMillis = 30_000L)
            },
            appVersion = "4.5.0",
            nowNanos = { TimeUnit.MILLISECONDS.toNanos(nowMs) },
            sleepMillis = { ms ->
                sleeps += ms
                nowMs += ms
            },
        )
        val first = runCatching { provider.search(query, "Hello", 8) }.exceptionOrNull()
        check(first is ProviderHttpStatusException && first.statusCode == 429)
        check(sleeps.isEmpty() && calls == 1)
        check(ProviderSearchFailure.status(LyricsSource.MUSICBRAINZ, first).detail == "请求过于频繁（HTTP 429），请稍后重试。")

        nowMs += 1_000L
        val second = runCatching { provider.search(query, "Hello", 8) }.exceptionOrNull()
        check(second is ProviderHttpStatusException && second.statusCode == 429)
        check(sleeps.isEmpty() && calls == 1)

        nowMs += 30_000L
        runCatching { provider.search(query, "Hello", 8) }
        check(calls == 2)
    }

    private fun doesNotRetryNonTransientHttpErrors() {
        var calls = 0
        val provider = MusicBrainzProvider(
            http = fakeHttp { _, _ ->
                calls++
                throw ProviderHttpStatusException(400)
            },
            appVersion = "4.5.0",
            sleepMillis = { error("Must not sleep on non-retryable HTTP 400") },
        )
        val failure = runCatching { provider.search(query, "Hello", 8) }.exceptionOrNull()
        check(failure is ProviderHttpStatusException && failure.statusCode == 400)
        check(calls == 1)
        check(ProviderSearchFailure.status(LyricsSource.MUSICBRAINZ, failure).detail == "HTTP 400")
    }

    private fun cachesSuccessfulSearchesUntilTtlExpires() {
        var nowMs = 0L
        var calls = 0
        val provider = MusicBrainzProvider(
            http = fakeHttp { _, _ ->
                calls++
                OK_RESPONSE
            },
            appVersion = "4.5.0",
            nowNanos = { TimeUnit.MILLISECONDS.toNanos(nowMs) },
            sleepMillis = { ms -> nowMs += ms },
        )
        check(provider.search(query, "Hello", 8).size == 1)
        check(provider.search(query, "Hello", 8).size == 1)
        check(calls == 1)

        nowMs += 301_000L
        check(provider.search(query, "Hello", 8).size == 1)
        check(calls == 2)
    }

    private fun retriesWrappedHttpStatusExceptions() {
        var nowMs = 0L
        var calls = 0
        val provider = MusicBrainzProvider(
            http = fakeHttp { _, _ ->
                calls++
                if (calls == 1) {
                    throw IllegalStateException(
                        "Direct HTTPS fallback failed for musicbrainz.org",
                        ProviderHttpStatusException(503, retryAfterMillis = 1_500L),
                    )
                }
                OK_RESPONSE
            },
            appVersion = "4.5.0",
            nowNanos = { TimeUnit.MILLISECONDS.toNanos(nowMs) },
            sleepMillis = { ms -> nowMs += ms },
        )
        check(provider.search(query, "Hello", 8).size == 1)
        check(calls == 2 && nowMs == 1_500L)
    }

    private fun stopsImmediatelyWhenInterrupted() {
        var calls = 0
        val provider = MusicBrainzProvider(
            http = fakeHttp { _, _ ->
                calls++
                throw InterruptedException("cancelled")
            },
            appVersion = "4.5.0",
            sleepMillis = { error("Must not sleep after interruption") },
        )
        val failure = runCatching { provider.search(query, "Hello", 8) }.exceptionOrNull()
        check(failure is InterruptedException && calls == 1)
    }

    private fun fakeHttp(handler: (String, Map<String, String>) -> String): ProviderHttp = object : ProviderHttp {
        override fun get(url: String, headers: Map<String, String>): String = handler(url, headers)
        override fun postJson(url: String, body: String, headers: Map<String, String>): String = error("Unexpected POST")
        override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>): String = error("Unexpected POST")
    }
}

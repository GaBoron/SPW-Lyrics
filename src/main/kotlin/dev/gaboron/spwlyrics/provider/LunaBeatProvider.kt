package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.util.HexFormat

/** Fetches word-timed TTML lyrics from LunaBeat TTML Hub with local index caching and SHA-256 verification. */
class LunaBeatProvider(
    cacheDirectory: Path,
    private val http: ProviderHttp,
    clock: Clock = Clock.systemUTC(),
    indexHttp: ProviderHttp = http,
) : LyricsProvider, AutoCloseable {
    override val source: LyricsSource = LyricsSource.LUNABEAT
    private val index = LunaBeatIndexStore(cacheDirectory, indexHttp, clock)

    override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> =
        index.search(query, keywords, limit)

    override fun searchManual(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> =
        index.search(query, keywords, limit, manual = true)

    override fun searchManual(
        query: TrackQuery,
        keywords: String,
        limit: Int,
        onStatus: (ProviderSearchStatus) -> Unit,
    ): List<LyricsCandidate> = index.searchManual(query, keywords, limit, onStatus)

    override fun fetch(candidate: LyricsCandidate): LyricsDocument? = runCatching {
        val url = candidate.context["url"]?.takeIf { it.startsWith("$BASE_URL/") } ?: return null
        val bytes = http.getBytes(url)
        val expectedSha = candidate.context["sha256"]
        if (!expectedSha.isNullOrBlank()) {
            val actualSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            check(actualSha == expectedSha) { "LunaBeat TTML SHA-256 校验失败" }
        }
        val ttml = String(bytes, StandardCharsets.UTF_8)
        LyricsContentFilter.clean(TtmlCodec().parse(ttml, source), candidate)
    }.onFailure {
        if (it is InterruptedException || Thread.currentThread().isInterrupted) throw it
    }.getOrNull()

    override fun close() = index.close()

    companion object {
        const val BASE_URL = "https://2755337087.github.io/ttml-hub"
        const val API_BASE = "$BASE_URL/api/v1"
        const val MANIFEST_URL = "$API_BASE/manifest.json"
    }
}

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
import dev.gaboron.spwlyrics.domain.TrackQuery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToLong

/**
 * LRCLIB client supporting Lyricsfile 1.0 word-level synchronization as well as synced LRC and plain text.
 * Full word-synced results are parsed as [LyricsQuality.KARAOKE_SYNCED] and naturally outrank line-synced results.
 */
class LrclibProvider(
    private val http: ProviderHttp,
    private val appVersion: String = "4.5.0",
) : LyricsProvider {
    override val source = LyricsSource.LRCLIB
    private val headers = mapOf(
        "User-Agent" to "SPW-Lyrics/$appVersion (https://github.com/GaBoron/SPW-Lyrics; gaboron081@gmail.com)",
        "Accept" to "application/json",
    )

    override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> {
        if (keywords.isBlank() || limit <= 0) return emptyList()
        val url = "$BASE_URL/api/v2/search?q=${ProviderHttpClient.encode(keywords)}"
        val response = http.get(url, headers)
        val array = providerJson.parseToJsonElement(response) as? JsonArray
            ?: error("LRCLIB 搜索响应格式无效")
        return array.mapNotNull { it.asObject() }
            .mapNotNull(::toCandidate)
            .distinctBy { it.remoteId }
            .take(limit)
    }

    override fun fetch(candidate: LyricsCandidate): LyricsDocument? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("LRCLIB request cancelled")
        val id = candidate.remoteId.toLongOrNull() ?: return null
        val response = http.get("$BASE_URL/api/get/$id", headers)
        val item = providerJson.parseToJsonElement(response) as? JsonObject ?: return null
        val document = decodeRecord(item) ?: return null
        return LyricsContentFilter.clean(document, candidate)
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
    }
}

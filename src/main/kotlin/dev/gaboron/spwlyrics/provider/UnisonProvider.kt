package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.codec.OnlineLyricsDecoder
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToLong

/**
 * Queries the crowdsourced Unison lyrics API (open to OSI-licensed open-source apps).
 * Stores Unison song and curator links in document metadata for required attribution.
 */
class UnisonProvider(private val http: ProviderHttp) : LyricsProvider {
    override val source = LyricsSource.UNISON

    override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> {
        if (keywords.isBlank() || limit <= 0) return emptyList()
        val url = "$BASE_URL/lyrics/search?q=${ProviderHttpClient.encode(keywords)}"
        val root = providerJson.parseToJsonElement(http.get(url, HEADERS)) as? JsonObject
            ?: error("Unison 搜索响应无效")
        if (root.string("success") == "false") return emptyList()
        val items = root.array("data") ?: return emptyList()
        return items.mapNotNull { it.asObject() }
            .mapNotNull(::toCandidate)
            .distinctBy { it.remoteId }
            .take(limit)
    }

    override fun fetch(candidate: LyricsCandidate): LyricsDocument? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Unison request cancelled")
        val id = candidate.remoteId.toLongOrNull() ?: return null
        val root = providerJson.parseToJsonElement(http.get("$BASE_URL/lyrics/$id", HEADERS)) as? JsonObject ?: return null
        if (root.string("success") == "false") return null
        val data = root.obj("data") ?: return null
        val raw = data.string("lyrics")?.takeIf(String::isNotBlank) ?: return null
        val format = data.string("format")?.lowercase()
        val parsed = when {
            format == "ttml" || raw.trimStart().startsWith("<tt") -> TtmlCodec().parse(raw, source)
            else -> OnlineLyricsDecoder.parse(raw, source)
        }
        val videoId = (data.string("videoId") ?: candidate.context["videoId"])?.takeIf(SAFE_ID::matches)
        val submitter = data.obj("submitter")
        val submitterName = (submitter?.string("displayName") ?: candidate.context["submitterName"])
            ?.trim()?.takeIf(String::isNotEmpty)
        val submitterKeyId = (submitter?.string("keyId") ?: candidate.context["submitterKeyId"])
            ?.takeIf(SAFE_KEY_ID::matches)
        val attribution = buildMap<String, List<String>> {
            put("source_name", listOf("Unison"))
            if (videoId != null) put("source_url", listOf("$BASE_URL/song/$videoId"))
            if (submitterName != null) put("submitter_name", listOf(submitterName))
            if (submitterKeyId != null) put("submitter_url", listOf("$BASE_URL/curator/$submitterKeyId"))
        }
        return LyricsContentFilter.clean(parsed.copy(metadata = parsed.metadata + attribution), candidate)
    }

    private fun toCandidate(item: JsonObject): LyricsCandidate? {
        val id = item.long("id")?.toString() ?: return null
        val title = item.string("song")?.takeIf(String::isNotBlank) ?: return null
        val artist = item.string("artist").orEmpty()
        val durationSec = item.long("duration")
        val videoId = item.string("videoId")?.takeIf(SAFE_ID::matches)
        val isrc = item.string("isrc")?.takeIf(String::isNotBlank)
        val syncType = item.string("syncType")?.lowercase()
        val qualityHint = when (syncType) {
            "richsync", "syllable", "word" -> LyricsQuality.KARAOKE_SYNCED
            "linesync", "line", "synced" -> LyricsQuality.LINE_SYNCED
            else -> LyricsQuality.PLAIN
        }
        val submitter = item.obj("submitter")
        val submitterName = submitter?.string("displayName")?.trim()?.takeIf(String::isNotEmpty)
        val submitterKeyId = submitter?.string("keyId")?.takeIf(SAFE_KEY_ID::matches)
        return LyricsCandidate(
            source = source,
            remoteId = id,
            title = title,
            artists = TrackQuery.splitArtists(artist),
            album = item.string("album").orEmpty(),
            durationMs = durationSec?.takeIf { it > 0 }?.let { (it.toDouble() * 1_000.0).roundToLong() },
            qualityHint = qualityHint,
            externalIds = buildMap {
                if (isrc != null) put("isrc", isrc)
            },
            context = buildMap {
                if (videoId != null) put("videoId", videoId)
                if (submitterName != null) put("submitterName", submitterName)
                if (submitterKeyId != null) put("submitterKeyId", submitterKeyId)
            },
            metadata = CandidateMetadata.fields(
                "source" to "Unison",
                "source_url" to videoId?.let { "$BASE_URL/song/$it" },
                "submitter_name" to submitterName,
                "submitter_url" to submitterKeyId?.let { "$BASE_URL/curator/$it" },
            ),
        )
    }

    companion object {
        const val BASE_URL = "https://unison.betterlyrics.org"
        private val HEADERS = mapOf("Accept" to "application/json")
        private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,64}")
        private val SAFE_KEY_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}

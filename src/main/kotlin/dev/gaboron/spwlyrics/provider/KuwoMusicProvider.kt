package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.codec.KuwoLrcxCodec
import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToLong

/**
 * Kuwo Music provider using `search.kuwo.cn/r.s` for search and `newlyric.kuwo.cn` for LRCX
 * word-synced lyrics, with fallback to the H5 line-synced `songinfoandlrc` endpoint.
 */
class KuwoMusicProvider(private val http: ProviderHttp) : LyricsProvider {
    override val source = LyricsSource.KUWO

    override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> {
        if (keywords.isBlank() || limit <= 0) return emptyList()
        val url = "$SEARCH_URL?all=${ProviderHttpClient.encode(keywords)}" +
            "&ft=music&rformat=json&encoding=utf8&rn=${limit.coerceIn(1, 30)}" +
            "&pn=0&vipver=1&show_copyright_off=1&newsearch=1"
        val raw = http.get(url, HEADERS)
        val root = providerJson.parseToJsonElement(normalizeSingleQuotedJson(raw)) as? JsonObject
            ?: error("酷我搜索响应格式无效")
        val items = root.array("abslist") ?: return emptyList()
        return items.mapNotNull { it.asObject() }
            .mapNotNull(::toCandidate)
            .distinctBy { it.remoteId }
            .take(limit)
    }

    override fun fetch(candidate: LyricsCandidate): LyricsDocument? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Kuwo request cancelled")
        val rid = candidate.remoteId.removePrefix("MUSIC_").takeIf { it.isNotBlank() && it.all(Char::isDigit) }
            ?: return null
        val lrcx = runCatching { fetchLrcx(rid) }.onFailure(::rethrowCancellation).getOrNull()
        if (lrcx != null) {
            LyricsContentFilter.clean(lrcx, candidate)?.let { return it }
        }
        val fallback = runCatching { fetchH5LineSynced(rid) }.onFailure(::rethrowCancellation).getOrNull()
        return fallback?.let { LyricsContentFilter.clean(it, candidate) }
    }

    private fun fetchLrcx(rid: String): LyricsDocument? {
        val params = "user=12345,web,web,web&requester=localhost&req=1&rid=MUSIC_$rid&lrcx=1"
        val encrypted = KuwoLrcxCodec.encryptRequestParams(params)
        val bytes = http.getBytes("$NEWLYRIC_URL?$encrypted", HEADERS)
        val decrypted = KuwoLrcxCodec.decryptPayload(bytes) ?: return null
        return KuwoLrcxCodec.parse(decrypted, source)
    }

    private fun fetchH5LineSynced(rid: String): LyricsDocument? {
        val response = http.get("$H5_LYRIC_URL?musicId=$rid&httpsStatus=1", HEADERS)
        val root = providerJson.parseToJsonElement(response) as? JsonObject ?: return null
        val rows = root.obj("data")?.array("lrclist") ?: return null
        val lines = rows.mapNotNull { element ->
            val row = element.asObject() ?: return@mapNotNull null
            val text = row.string("lineLyric")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val seconds = row.string("time")?.toDoubleOrNull() ?: return@mapNotNull null
            if (!seconds.isFinite() || seconds < 0.0) return@mapNotNull null
            LyricLine(startMs = (seconds * 1_000.0).roundToLong(), endMs = null, text = unescapeHtml(text))
        }
        return lines.takeIf { it.isNotEmpty() }?.let { LyricsDocument(source, LyricsFormat.LRC, it) }
    }

    private fun toCandidate(item: JsonObject): LyricsCandidate? {
        val rawId = item.string("MUSICRID") ?: item.string("DC_TARGETID") ?: return null
        val rid = rawId.removePrefix("MUSIC_").takeIf { it.isNotBlank() && it.all(Char::isDigit) } ?: return null
        val title = unescapeHtml((item.string("SONGNAME") ?: item.string("NAME")).orEmpty()).trim()
        if (title.isEmpty()) return null
        val artistRaw = unescapeHtml(item.string("ARTIST").orEmpty()).trim()
        val album = unescapeHtml(item.string("ALBUM").orEmpty()).trim()
        val durationSec = item.string("DURATION")?.toLongOrNull() ?: item.long("DURATION")
        val cover = item.string("hts_MVPIC")?.takeIf(String::isNotBlank)
            ?: item.string("web_albumpic_short")?.takeIf(String::isNotBlank)
                ?.let { "https://img1.kuwo.cn/star/albumcover/${it.replaceFirst("120/", "500/")}" }
        return LyricsCandidate(
            source = source,
            remoteId = rid,
            title = title,
            artists = TrackQuery.splitArtists(artistRaw),
            album = album,
            durationMs = durationSec?.takeIf { it > 0 }?.times(1_000L),
            qualityHint = LyricsQuality.KARAOKE_SYNCED,
            externalIds = mapOf("kuwoId" to rid),
            metadata = CandidateMetadata.fields("cover_url" to cover),
        )
    }

    private fun rethrowCancellation(error: Throwable) {
        if (error is InterruptedException || Thread.currentThread().isInterrupted) throw error
    }

    companion object {
        const val SEARCH_URL = "https://search.kuwo.cn/r.s"
        const val NEWLYRIC_URL = "https://newlyric.kuwo.cn/newlyric.lrc"
        const val H5_LYRIC_URL = "https://m.kuwo.cn/newh5/singles/songinfoandlrc"
        private val HEADERS = mapOf("Referer" to "https://www.kuwo.cn/")

        /** Converts Kuwo's single-quoted JS object literals into strict JSON. */
        internal fun normalizeSingleQuotedJson(input: String): String {
            val out = StringBuilder(input.length + 32)
            var inSingle = false
            var inDouble = false
            var escaped = false
            for (ch in input) {
                if (escaped) {
                    if (inSingle && ch == '\'') out.append('\'') else out.append('\\').append(ch)
                    escaped = false
                    continue
                }
                when {
                    inSingle -> when (ch) {
                        '\\' -> escaped = true
                        '\'' -> {
                            out.append('"')
                            inSingle = false
                        }
                        '"' -> out.append("\\\"")
                        else -> out.append(ch)
                    }
                    inDouble -> {
                        out.append(ch)
                        when (ch) {
                            '\\' -> escaped = true
                            '"' -> inDouble = false
                        }
                    }
                    ch == '\'' -> {
                        out.append('"')
                        inSingle = true
                    }
                    ch == '"' -> {
                        out.append('"')
                        inDouble = true
                    }
                    else -> out.append(ch)
                }
            }
            return out.toString()
        }

        private fun unescapeHtml(value: String): String = value
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
    }
}

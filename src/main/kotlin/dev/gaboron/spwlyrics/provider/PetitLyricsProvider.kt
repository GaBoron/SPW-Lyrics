package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.codec.PetitLyricsWsyCodec
import dev.gaboron.spwlyrics.codec.TtmlXmlDocument
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * PetitLyrics API client (`p1.petitlyrics.com/api/GetPetitLyricsData.php`).
 * Parses open WSY/LSY XML when returned and falls back to plain UTF-8 text; proprietary binary
 * `MHDROBJT` containers are intentionally not decrypted.
 */
class PetitLyricsProvider(private val http: ProviderHttp) : LyricsProvider {
    override val source = LyricsSource.PETITLYRICS

    override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> {
        if (keywords.isBlank() || limit <= 0) return emptyList()
        val form = linkedMapOf(
            "key_title" to query.title.ifBlank { keywords },
            "key_artist" to query.artists.firstOrNull().orEmpty(),
            "lyricsType" to "1",
            "sdkVer" to "1.3.1",
            "userId" to "0",
            "appName" to "petitlyrics_android",
            "pkgName" to "com.ca51.petitlyrics",
            "clientAppId" to CLIENT_APP_ID,
            "terminalType" to "10",
            "maxCount" to limit.coerceIn(1, 20).toString(),
            "index" to "0",
        )
        val xml = http.postForm(ENDPOINT, form)
        val songs = parseSongs(xml)
        return songs.mapNotNull(::toCandidate).distinctBy { it.remoteId }.take(limit)
    }

    override fun fetch(candidate: LyricsCandidate): LyricsDocument? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("PetitLyrics request cancelled")
        val id = candidate.remoteId.takeIf { it.isNotBlank() && it.all(Char::isDigit) } ?: return null
        val xmlSynced = runCatching { requestLyricsById(id, lyricsType = "3") }
            .onFailure(::rethrowCancellation).getOrNull()
        val syncedDoc = xmlSynced?.let { song ->
            val decoded = decodePayload(song.lyricsData) ?: return@let null
            PetitLyricsWsyCodec.parseXml(decoded, source)
        }
        if (syncedDoc != null) {
            return LyricsContentFilter.clean(syncedDoc, candidate)
        }
        val plainSong = runCatching { requestLyricsById(id, lyricsType = "1") }
            .onFailure(::rethrowCancellation).getOrNull() ?: return null
        val plainText = decodePayload(plainSong.lyricsData) ?: return null
        // Skip binary MHDROBJT headers rather than showing garbage as plain lyrics.
        if (plainText.startsWith("MHDROBJT")) return null
        return PetitLyricsWsyCodec.parsePlain(plainText, source)?.let { LyricsContentFilter.clean(it, candidate) }
    }

    private fun requestLyricsById(lyricsId: String, lyricsType: String): SongEntry? {
        val form = linkedMapOf(
            "key_lyricsId" to lyricsId,
            "lyricsType" to lyricsType,
            "sdkVer" to "1.3.1",
            "userId" to "0",
            "appName" to "petitlyrics_android",
            "pkgName" to "com.ca51.petitlyrics",
            "clientAppId" to CLIENT_APP_ID,
            "terminalType" to "10",
            "maxCount" to "1",
            "index" to "0",
        )
        return parseSongs(http.postForm(ENDPOINT, form)).firstOrNull()
    }

    private fun decodePayload(base64: String): String? {
        if (base64.isBlank()) return null
        val bytes = runCatching { Base64.getMimeDecoder().decode(base64.trim()) }.getOrNull() ?: return null
        if (bytes.size >= 8 && String(bytes, 0, 8, StandardCharsets.ISO_8859_1) == "MHDROBJT") {
            return "MHDROBJT"
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun toCandidate(song: SongEntry): LyricsCandidate? {
        if (song.lyricsId.isBlank() || song.title.isBlank()) return null
        val qualityHint = when (song.availableLyricsType) {
            3 -> LyricsQuality.KARAOKE_SYNCED
            2 -> LyricsQuality.LINE_SYNCED
            else -> LyricsQuality.PLAIN
        }
        return LyricsCandidate(
            source = source,
            remoteId = song.lyricsId,
            title = song.title,
            artists = TrackQuery.splitArtists(song.artist),
            album = song.album,
            durationMs = song.durationMs?.takeIf { it > 0 },
            qualityHint = qualityHint,
            externalIds = buildMap {
                song.isrc.takeIf(String::isNotBlank)?.let { put("isrc", it) }
            },
            metadata = CandidateMetadata.fields(
                "composer" to song.composer.takeIf(String::isNotBlank),
                "lyricist" to song.writer.takeIf(String::isNotBlank),
                "source" to "PetitLyrics",
            ),
        )
    }

    private fun parseSongs(xml: String): List<SongEntry> {
        val doc = runCatching { TtmlXmlDocument.parse(xml.trim().removePrefix("\uFEFF")) }.getOrNull() ?: return emptyList()
        val nodes = doc.getElementsByTagName("song")
        return (0 until nodes.length).mapNotNull { index ->
            val el = nodes.item(index) as? Element ?: return@mapNotNull null
            SongEntry(
                lyricsId = childText(el, "lyricsId"),
                title = childText(el, "title"),
                artist = childText(el, "artist"),
                album = childText(el, "album"),
                durationMs = childText(el, "duration").toLongOrNull(),
                isrc = childText(el, "isrc"),
                writer = childText(el, "writer"),
                composer = childText(el, "composer"),
                availableLyricsType = childText(el, "availableLyricsType").toIntOrNull() ?: 1,
                lyricsData = childText(el, "lyricsData"),
            )
        }
    }

    private fun childText(parent: Element, tagName: String): String {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node.nodeName == tagName) {
                return node.textContent.orEmpty().trim()
            }
        }
        return ""
    }

    private fun rethrowCancellation(error: Throwable) {
        if (error is InterruptedException || Thread.currentThread().isInterrupted) throw error
    }

    private data class SongEntry(
        val lyricsId: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long?,
        val isrc: String,
        val writer: String,
        val composer: String,
        val availableLyricsType: Int,
        val lyricsData: String,
    )

    companion object {
        const val ENDPOINT = "https://p1.petitlyrics.com/api/GetPetitLyricsData.php"
        private const val CLIENT_APP_ID = "p1110417"
    }
}

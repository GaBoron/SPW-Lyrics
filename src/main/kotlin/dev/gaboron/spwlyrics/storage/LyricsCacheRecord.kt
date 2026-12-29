package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.codec.MetadataLyricsExport
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.MetadataTtmlWriter
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@OptIn(ExperimentalSerializationApi::class)
internal val cacheJson = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
    encodeDefaults = true
}

// Required on disk, without defaults. Bump for TTML parsing, filtering or export rule changes.
private const val CONVERSION_VERSION = 1

@Serializable
internal data class LyricsCacheRecord(
    val version: Int,
    val conversionVersion: Int,
    val encoderVersion: Int,
    val cachedAtMs: Long,
    val track: Track,
    val source: Source,
    val lyrics: Representations,
    val origin: CacheOrigin?,
) {
    @Serializable
    data class Track(val key: String, val title: String, val artists: List<String>, val album: String)

    @Serializable
    data class Source(
        val provider: LyricsSource,
        val format: LyricsFormat,
        val selectionKey: String,
        val candidate: LyricsCandidate?,
        val metadata: Map<String, List<String>>,
        val romanizationFirst: Boolean,
        val nativeTtml: Boolean,
    )

    @Serializable
    data class Representations(val ttml: String, val elrc: String?, val spl: String?)

    fun current() = version == LYRICS_CACHE_MODEL_VERSION && conversionVersion == CONVERSION_VERSION &&
        encoderVersion == SpwLyricsEncoder.VERSION && lyrics.ttml.isNotBlank() && fullKey.matches(track.key)

    fun restore(): CachedLyrics {
        val lines = if (source.nativeTtml) {
            val parsed = TtmlCodec().parse(lyrics.ttml, source.provider)
            val candidate = source.candidate
            if (candidate == null) parsed.lines else requireNotNull(LyricsContentFilter.clean(parsed, candidate)).lines
        } else MetadataTtmlWriter.readPreservedRows(lyrics.ttml)
        require(lines.any { it.text.isNotBlank() })
        val document = LyricsDocument(
            source.provider, source.format, lines, source.metadata,
            lyrics.ttml.takeIf { source.nativeTtml }, source.romanizationFirst,
        )
        // Playback has its own rules for simultaneous voices and untimed rows.
        return CachedLyrics(document, SpwLyricsEncoder.preencode(document), cachedAtMs,
            selectionKey = source.selectionKey, candidate = source.candidate, origin = origin)
    }

    companion object {
        private val fullKey = Regex("[a-f0-9]{64}")

        fun read(path: Path): LyricsCacheRecord? {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > 32L * 1024 * 1024) return null
            val text = Files.newInputStream(path, READ, NOFOLLOW_LINKS).bufferedReader().use { it.readText() }
            return try {
                cacheJson.decodeFromString<LyricsCacheRecord>(text).takeIf { it.current() }
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        fun create(query: TrackQuery, value: CachedLyrics, origin: CacheOrigin?): LyricsCacheRecord {
            val doc = value.document
            fun export(format: MetadataLyricsFormat): String? {
                if (doc.lines.any { it.startMs == null }) return null
                return try {
                    MetadataLyricsExport.encode(doc, format).takeIf(String::isNotBlank)
                } catch (_: IllegalArgumentException) {
                    null // Some native spans cannot be flattened into inline timestamps.
                }
            }
            return LyricsCacheRecord(
                LYRICS_CACHE_MODEL_VERSION, CONVERSION_VERSION, SpwLyricsEncoder.VERSION, value.savedAtEpochMs,
                Track(query.key, query.title, query.artists, query.album),
                Source(doc.source, doc.format, value.selectionKey, value.candidate, doc.metadata,
                    doc.romanizationFirst, doc.rawTtml != null),
                Representations(
                    doc.rawTtml ?: MetadataTtmlWriter.write(doc, preserveRows = true),
                    export(MetadataLyricsFormat.ENHANCED_LRC), export(MetadataLyricsFormat.SPL),
                ),
                origin,
            )
        }
    }
}

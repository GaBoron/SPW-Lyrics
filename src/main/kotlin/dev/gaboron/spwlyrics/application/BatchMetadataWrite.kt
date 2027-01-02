package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.codec.MetadataLyricsExport
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.selectParts
import dev.gaboron.spwlyrics.domain.AudioMetadataField
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.domain.OnlineMetadataImport
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.availableParts
import dev.gaboron.spwlyrics.storage.AudioMetadataSnapshot
import dev.gaboron.spwlyrics.storage.AudioMetadataStore
import dev.gaboron.spwlyrics.storage.FileAudioMetadataStore
import java.nio.file.Path

internal data class BatchMetadataOptions(
    val fields: Set<AudioMetadataField> = setOf(AudioMetadataField.TITLE, AudioMetadataField.ARTIST, AudioMetadataField.ALBUM),
    val lyrics: Boolean = false,
    val cover: Boolean = false,
    val fillMissing: Boolean = true,
    val lyricsFormat: MetadataLyricsFormat = MetadataLyricsFormat.TTML,
    val lyricsParts: Set<LyricsPart> = LyricsPart.ALL,
) {
    val hasSelection get() = fields.isNotEmpty() || lyrics || cover
}

/** Uses the same verified, recoverable tag transaction as the individual editor. */
internal class BatchMetadataWriter(
    private val resolver: LyricsResolver,
    private val store: AudioMetadataStore = FileAudioMetadataStore(),
    private val artwork: OnlineArtworkImport = OnlineArtworkImport(),
    private val afterLyricsSaved: (AudioMetadataSnapshot) -> Unit = {},
    private val resolveChorus: (TrackQuery, LyricsCandidate?) -> TrackChorus? = { _, _ -> null },
) {
    fun write(query: TrackQuery, resolved: ResolvedLyrics, options: BatchMetadataOptions): String {
        val original = store.read(Path.of(query.path))
        val fields = options.fields.filter { !options.fillMissing || original.metadata[it].isBlank() }.toSet()
        val cover = options.cover && (!options.fillMissing || original.metadata.cover == null)
        val lyrics = options.lyrics && (!options.fillMissing || original.metadata.lyrics.isBlank())
        if (fields.isEmpty() && !cover && !lyrics) return "已有所选数据，无需补充"

        val document = resolved.document
        val lyricsText = if (lyrics && document.availableParts().any { it in options.lyricsParts }) {
            // Credits remain with the original lyrics. An auxiliary-only export contains only the selected text.
            val selected = if (LyricsPart.ORIGINAL in options.lyricsParts) document
            else document.copy(lines = document.lines.filterNot(LyricLine::sourceCredit))
            MetadataLyricsExport.encode(selected.selectParts(options.lyricsParts), options.lyricsFormat)
        } else null
        val missingLyrics = if (lyrics && lyricsText == null) "来源未提供所选歌词内容，已保留原歌词。" else ""

        val nonChorusFields = fields - AudioMetadataField.CHORUS
        var candidate = if (nonChorusFields.isNotEmpty() || cover) resolver.metadata(resolved.candidate) else resolved.candidate
        if (AudioMetadataField.CHORUS in fields) {
            resolveChorus(query, candidate)?.let { chorus ->
                candidate = candidate.copy(metadata = candidate.metadata + ("chorus" to listOf(chorus.formatRange())))
            }
        }
        var pending = OnlineMetadataImport.from(candidate).copy(
            selected = fields, coverSelected = cover, lyricsSelected = lyrics, lyricsText = lyricsText,
        )
        if (cover) {
            pending = artwork.retry(pending)
            check(pending.cover != null) { pending.coverNotice ?: "此候选没有可写入的封面，请单独选择封面后重试。" }
        }
        val edited = pending.apply(original.metadata)
        if (edited == original.metadata) return missingLyrics.ifEmpty { "此来源没有可补充的所选数据" }
        val saved = store.save(original, edited)
        val refreshNotice = if (saved.snapshot.metadata.lyrics != original.metadata.lyrics) {
            runCatching { afterLyricsSaved(saved.snapshot) }.exceptionOrNull()
                ?.let { "歌词已写入，但播放刷新失败，请切歌后重试。" }.orEmpty()
        } else ""
        return "已写入元数据。${saved.notice}$missingLyrics$refreshNotice"
    }

    fun writeChorusOnly(query: TrackQuery, options: BatchMetadataOptions): String {
        val original = store.read(Path.of(query.path))
        if (options.fillMissing && original.metadata[AudioMetadataField.CHORUS].isNotBlank()) {
            return "已有所选数据，无需补充"
        }
        val chorus = resolveChorus(query, null) ?: return "未找到可靠匹配的副歌点"
        val edited = original.metadata.copy(
            fields = original.metadata.fields + (AudioMetadataField.CHORUS to chorus.formatRange()),
        )
        if (edited == original.metadata) return "已有所选数据，无需补充"
        val saved = store.save(original, edited)
        return "已写入副歌点。${saved.notice}"
    }
}

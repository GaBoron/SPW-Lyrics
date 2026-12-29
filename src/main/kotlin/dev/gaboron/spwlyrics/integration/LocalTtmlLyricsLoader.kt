package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.application.LocalLyricsConversion
import dev.gaboron.spwlyrics.domain.LyricsDocument
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import org.jaudiotagger.audio.AudioFileIO
import dev.gaboron.spwlyrics.storage.EmbeddedLyricsTags
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.codec.LrcCodec
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource

/** Reads local content in the playback callback without involving online providers. */
internal class LocalTtmlLyricsLoader(
    private val conversion: LocalLyricsConversion = LocalLyricsConversion(),
    private val readEmbedded: (Path) -> String? = ::readEmbeddedLyrics,
) {
    private data class Stamp(val size: Long, val modified: FileTime)
    private data class Snapshot(val stamps: List<Stamp?>, val document: LyricsDocument?, val original: LyricsDocument?)
    private data class Key(val audio: Path, val embeddedOnly: Boolean, val sidecarExtension: String? = null)
    private val snapshots = object : LinkedHashMap<Key, Snapshot>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Snapshot>?): Boolean = size > 64
    }

    /** Observe a single local source for API readers. Only SPW decides playback order. */
    fun observeOriginal(audioPath: String) {
        load(audioPath, embeddedOnly = false)
    }

    fun loadEmbedded(audioPath: String): LyricsDocument? = load(audioPath, embeddedOnly = true)

    fun loadSavedSidecar(audioPath: String, extension: String): LyricsDocument? {
        if (extension !in setOf("ttml", "spl", "lrc")) return null
        val audio = localMediaPath(audioPath) ?: return null
        val stem = audio.fileName.toString().substringBeforeLast('.', audio.fileName.toString())
        val sidecar = audio.resolveSibling("$stem.$extension")
        val key = Key(audio, false, extension)
        val stamps = listOf(stamp(sidecar))
        synchronized(snapshots) { snapshots[key]?.takeIf { it.stamps == stamps }?.let { return it.document } }
        val document = if (stamps.single() == null) null else runCatching {
            MetadataLyricsImport.preview(MetadataLyricsImport.read(sidecar))
        }.onFailure { PluginLog.taskFailure("读取已保存的外置歌词失败", it) }.getOrNull()
        synchronized(snapshots) { snapshots[key] = Snapshot(stamps, document, document) }
        return document
    }

    /** Public readers only inspect content already correlated with a playback callback. */
    fun original(audioPath: String, embeddedOnly: Boolean): LyricsDocument? {
        val audio = localMediaPath(audioPath) ?: return null
        return synchronized(snapshots) { snapshots[Key(audio, embeddedOnly)]?.original }
    }

    fun invalidate(audioPath: String) {
        val audio = localMediaPath(audioPath) ?: return
        synchronized(snapshots) { snapshots.keys.removeAll { it.audio == audio } }
    }

    private fun load(audioPath: String, embeddedOnly: Boolean): LyricsDocument? = runCatching {
        val audio = localMediaPath(audioPath) ?: return null
        val key = Key(audio, embeddedOnly)
        val stem = audio.fileName.toString().substringBeforeLast('.', audio.fileName.toString())
        val lrc = audio.resolveSibling("$stem.lrc")
        val ttml = audio.resolveSibling("$stem.ttml")
        val spl = audio.resolveSibling("$stem.spl")
        val files = if (embeddedOnly) emptyList() else listOf(lrc, ttml, spl)
        val stamps = (listOf(audio) + files).map(::stamp)
        if (stamps.first() == null) {
            synchronized(snapshots) { snapshots.remove(key) }
            return null
        }
        synchronized(snapshots) { snapshots[key]?.takeIf { it.stamps == stamps }?.let { return it.document } }
        val embedded = readEmbedded(audio)?.takeIf(String::isNotBlank)
        val sidecars = files.filterIndexed { index, _ -> stamps[index + 1] != null }
        val raw = when {
            sidecars.isEmpty() -> embedded
            embedded == null && sidecars.size == 1 -> readSidecar(sidecars.single())
            else -> null
        }
        val document = if (embeddedOnly) MetadataLyricsImport.preview(raw.orEmpty())
            ?: LyricsDocument(LyricsSource.LOCAL, LyricsFormat.PLAIN, emptyList()) else raw?.let(conversion::parse)
        val original = document ?: raw?.let { text -> runCatching {
            if (text.trimStart().startsWith('<')) MetadataLyricsImport.preview(text)
            else LrcCodec.parse(text, LyricsSource.LOCAL)
        }.getOrNull() }
        synchronized(snapshots) { snapshots[key] = Snapshot(stamps, document, original) }
        document
    }.onFailure {
        PluginLog.taskFailure("解析本地歌词失败", it)
        invalidate(audioPath)
    }.getOrNull()

    private fun stamp(path: Path): Stamp? = runCatching {
        Files.readAttributes(path, BasicFileAttributes::class.java).takeIf { it.isRegularFile }
            ?.let { Stamp(it.size(), it.lastModifiedTime()) }
    }.getOrNull()

    private fun readSidecar(path: Path): String? = runCatching {
        if (!Files.isRegularFile(path) || Files.size(path) > MAX_SIDECAR_BYTES) null
        else Files.readString(path)
    }.onFailure { PluginLog.taskFailure("读取外置歌词失败", it) }.getOrNull()

    private companion object {
        const val MAX_SIDECAR_BYTES = 4_000_000L
    }
}

private fun readEmbeddedLyrics(audio: Path): String? = runCatching {
    val tag = AudioFileIO.read(audio.toFile()).tag ?: return null
    EmbeddedLyricsTags.read(tag).takeIf(String::isNotBlank)
}.getOrNull()

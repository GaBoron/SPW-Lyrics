package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.application.generation.retimeWords
import dev.gaboron.spwlyrics.codec.MetadataLyricsExport
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.codec.MissingLyricTimestamp
import dev.gaboron.spwlyrics.codec.alignedTtml
import dev.gaboron.spwlyrics.codec.SecondaryTimingConflict
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.storage.GenerationFiles
import dev.gaboron.spwlyrics.storage.GenerationRevision
import dev.gaboron.spwlyrics.storage.replaceGenerationFile
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class GenerationDraft(
    val revision: GenerationRevision,
    val sourceName: String,
    val source: LyricsDocument,
    val result: LyricsDocument? = null,
    val estimatedRows: List<Int> = emptyList(),
)

internal class GenerationSkipped(message: String) : IllegalStateException(message)

/** Generate drafts without touching the library; only an explicit save may change lyrics. */
internal class LyricsGeneration(
    private val root: Path,
    private val cachedDocument: (TrackQuery) -> LyricsDocument? = { null },
    private val files: GenerationFiles = GenerationFiles(root),
) {
    private val drafts = root.resolve("草稿")

    fun draftKeys(): Set<String> = if (Files.notExists(drafts)) emptySet() else Files.list(drafts).use { paths ->
        paths.map { it.fileName.toString() }.filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }.toList().toSet()
    }

    fun canRestore(audio: Path) = files.canRestore(audio)

    fun open(track: TrackQuery, audio: Path, loadDraft: Boolean = true): GenerationDraft {
        val revision = files.revision(audio)
        val path = draftPath(track)
        if (loadDraft && Files.isRegularFile(path)) {
            val draft = Json.decodeFromString<GenerationDraft>(Files.readString(path))
            if (draft.revision == revision) return draft
        }
        for (extension in GenerationFiles.extensions) {
            if (revision.sidecars[extension] == null) continue
            val file = files.sidecar(audio, extension)
            val source = withTimestamps { readSidecar(file, extension) } ?: continue
            return GenerationDraft(revision, file.fileName.toString(), source)
        }
        val embedded = runCatching { files.embedded(audio) }
        val source = withTimestamps { embedded.getOrNull()?.let(MetadataLyricsImport::preview) }
        if (source != null) return GenerationDraft(revision, "内嵌歌词", source)
        val cached = cachedDocument(track)
        if (cached != null) return GenerationDraft(revision, "本地缓存", cached)
        embedded.getOrThrow()
        throw GenerationSkipped("未找到逐行歌词，请先在手动搜索中选择歌词，或放入同名 TTML、SPL、LRC 文件。")
    }

    // Plain lyrics may coexist with timed lyrics in the tags or cache. Other parse errors
    // remain visible so a damaged file cannot silently change the source.
    private fun withTimestamps(read: () -> LyricsDocument?) = try {
        read()
    } catch (_: MissingLyricTimestamp) {
        null
    }

    private fun readSidecar(file: Path, extension: String): LyricsDocument? {
        val raw = try {
            MetadataLyricsImport.read(file)
        } catch (error: IllegalArgumentException) {
            if (extension != "lrc" || error.cause !is CharacterCodingException) throw error
            // A legacy mainland LRC may be GBK. Never retry malformed TTML or a syntax error as another charset.
            val bytes = Files.newInputStream(file).use { it.readNBytes(4_000_001) }
            if (bytes.size > 4_000_000 || bytes.firstOrNull()?.toInt() in listOf(-1, -2)) throw error
            Charset.forName("GB18030").newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        }
        return MetadataLyricsImport.preview(raw)
    }

    fun editorInput(track: TrackQuery, audio: Path, editor: LyricsDocument?): GenerationDraft {
        val input = if (editor == null) open(track, audio, loadDraft = false)
            else GenerationDraft(files.revision(audio), "编辑中的歌词", editor)
        requireLineTiming(input.source)
        return input
    }

    fun generate(track: TrackQuery, audio: Path, align: (LyricsDocument) -> LyricsDocument) =
        generate(audio, open(track, audio, loadDraft = false), align)

    fun generate(audio: Path, draft: GenerationDraft, align: (LyricsDocument) -> LyricsDocument): GenerationDraft {
        val source = draft.source
        requireLineTiming(source)
        // MetadataTimedLyricsReader applied [offset:] when parsing. Never emit it a second time.
        var aligned = align(source).copy(rawTtml = null, metadata = source.metadata - "offset")
        check(aligned.lines.size == source.lines.size && aligned.lines.indices.all { index ->
            val previous = source.lines[index]
            val next = aligned.lines[index]
            previous.copy(startMs = next.startMs, endMs = next.endMs, words = next.words) == next &&
                (!(previous.sourceCredit || previous.background || previous.words.isNotEmpty()) || previous == next)
        }) { "生成结果改变了原歌词的文本、声部或已有逐字时间。" }
        check(aligned.lines.indices.any { source.lines[it].words.isEmpty() && aligned.lines[it].words.isNotEmpty() }) {
            "没有可新增的逐字时间，请检查原歌词时间标记。"
        }
        val ttml = if (source.rawTtml == null) MetadataLyricsExport.encode(aligned, MetadataLyricsFormat.TTML)
        else {
            try {
                alignedTtml(source, aligned)
            } catch (conflict: SecondaryTimingConflict) {
                // Standalone translations bind to paragraph starts. Restore those clocks
                // without dropping the new timed spans from the affected or adjacent lines.
                val affected = conflict.affected.toSet()
                val clocks = affected.flatMap { i -> listOfNotNull(source.lines[i].startMs, aligned.lines[i].startMs) }
                val revised = aligned.lines.mapIndexed { i, line ->
                    val before = source.lines[i]
                    val start = before.startMs ?: return@mapIndexed line
                    if (line == before || line.words.isEmpty() || i !in affected && clocks.none {
                            kotlin.math.abs(start - it) <= 1200 || kotlin.math.abs(line.words.first().startMs - it) <= 1200
                        }) return@mapIndexed line
                    val end = line.words.last().endMs
                    if (end - start < line.words.size) throw conflict
                    val words = if (line.words.first().startMs >= start) line.words
                        else retimeWords(line.words, start, end)
                    line.copy(startMs = start, words = words)
                }
                aligned = aligned.copy(lines = revised)
                alignedTtml(source, aligned)
            }
        }
        check(MetadataLyricsImport.preview(ttml)?.lines?.any { it.words.isNotEmpty() } == true) { "TTML 逐字时间校验失败。" }
        check(files.revision(audio) == draft.revision) { "生成期间歌曲或歌词已改变，请重新生成。" }
        return draft.copy(result = aligned.copy(format = LyricsFormat.TTML, rawTtml = ttml))
    }

    private fun requireLineTiming(source: LyricsDocument) {
        if (source.isInstrumental) throw GenerationSkipped("已跳过纯音乐。")
        val leads = source.lines.filter { !it.sourceCredit && !it.background && it.text.isNotBlank() }
        if (leads.isEmpty() || leads.any { it.startMs == null }) {
            throw GenerationSkipped("缺少逐行时间，请使用“手动搜索歌词”导入。")
        }
        if (leads.all { it.words.isNotEmpty() }) throw GenerationSkipped("已有完整的逐字时间。")
    }

    fun remember(track: TrackQuery, draft: GenerationDraft) {
        replaceGenerationFile(draftPath(track), Json.encodeToString(draft).toByteArray())
    }

    fun save(track: TrackQuery, audio: Path, draft: GenerationDraft, format: MetadataLyricsFormat, embedded: Boolean): GenerationDraft {
        val result = checkNotNull(draft.result) { "尚未生成逐字歌词。" }
        val extension = extension(format)
        val text = if (format == MetadataLyricsFormat.TTML) checkNotNull(result.rawTtml)
            else MetadataLyricsExport.encode(result, format)
        val target = if (embedded) GenerationFiles.EMBEDDED else extension
        val saved = draft.copy(revision = files.save(audio, draft.revision, target, text))
        remember(track, saved)
        return saved
    }

    fun restore(track: TrackQuery, audio: Path) {
        files.restore(audio)
        Files.deleteIfExists(draftPath(track))
    }

    private fun draftPath(track: TrackQuery) = drafts.resolve(track.key + ".json")

    companion object {
        fun extension(format: MetadataLyricsFormat): String = when (format) {
            MetadataLyricsFormat.TTML -> "ttml"
            MetadataLyricsFormat.SPL -> "spl"
            MetadataLyricsFormat.ENHANCED_LRC -> "lrc"
            MetadataLyricsFormat.LRC -> error("普通 LRC 不保留逐字时间，请选择增强 LRC。")
        }
    }
}

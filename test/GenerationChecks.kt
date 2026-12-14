package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.LyricsGeneration
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.domain.AudioMetadata
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.storage.AudioFileRevision
import dev.gaboron.spwlyrics.storage.AudioMetadataSaved
import dev.gaboron.spwlyrics.storage.AudioMetadataSnapshot
import dev.gaboron.spwlyrics.storage.AudioMetadataStore
import dev.gaboron.spwlyrics.storage.GenerationFiles
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

internal object GenerationChecks {
    fun run() {
        val directory = Files.createTempDirectory("lyrics-generation-")
        try {
            val audio = Files.write(directory.resolve("song.flac"), byteArrayOf(1, 2, 3)).toRealPath()
            val track = TrackQuery("song", listOf("artist"), "", path = audio.toString())
            val tags = MemoryTags()
            val files = GenerationFiles(directory, tags)
            val generation = LyricsGeneration(directory, files = files)
            val lrc = directory.resolve("song.lrc")
            val ttml = directory.resolve("song.ttml")
            val spl = directory.resolve("song.spl")
            Files.writeString(lrc, "没有行时间")
            check(runCatching { generation.generate(track, audio, ::align) }.exceptionOrNull() is
                dev.gaboron.spwlyrics.application.GenerationSkipped)
            val cached = checkNotNull(MetadataLyricsImport.preview("[00:02.00]歌词"))
            val fromCache = LyricsGeneration(directory, { cached }, files)
            check(fromCache.generate(track, audio, ::align).source == cached)
            for (charset in listOf(Charsets.UTF_16, Charset.forName("GB18030"))) {
                val original = "[offset:100]\r\n[00:01.00]歌词\r\n[00:01.00]Lyrics\r\n".toByteArray(charset)
                Files.write(lrc, original)
                val draft = generation.generate(track, audio, ::align)
                check(draft.source.lines.single().startMs == 1100L)
                check(draft.source.lines.single().translation == "Lyrics")
                check(!generation.canRestore(audio) && Files.notExists(ttml))
                generation.remember(track, draft)
                check(generation.open(track, audio) == draft)
                val first = generation.save(track, audio, draft, MetadataLyricsFormat.ENHANCED_LRC, false)
                val exported = checkNotNull(MetadataLyricsImport.preview(Files.readString(lrc)))
                check(exported.lines.single().words.first().startMs == 1100L)
                val second = generation.save(track, audio, first, MetadataLyricsFormat.TTML, false)
                check(Files.readString(ttml).contains("x-translation"))
                val third = generation.save(track, audio, second, MetadataLyricsFormat.SPL, false)
                val fourth = generation.save(track, audio, third, MetadataLyricsFormat.SPL, true)
                check(tags.metadata.lyrics == Files.readString(spl))
                generation.save(track, audio, fourth, MetadataLyricsFormat.TTML, true)
                check(tags.metadata.lyrics == Files.readString(ttml))
                check(generation.canRestore(audio))
                generation.restore(track, audio)
                check(original.contentEquals(Files.readAllBytes(lrc)))
                check(Files.notExists(ttml) && Files.notExists(spl))
                check(tags.metadata.lyrics == "原标签" && !generation.canRestore(audio))
            }
            Files.writeString(ttml, """
                <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
                  <head><metadata><ttm:title>Song</ttm:title></metadata></head>
                  <body><div><p begin="1s" end="3s" ttm:agent="v1">歌词<span ttm:role="x-roman">ge ci</span></p></div></body>
                </tt>
            """.trimIndent())
            val edited = checkNotNull(MetadataLyricsImport.preview("[00:05.00]歌词"))
            val single = generation.generate(audio, generation.editorInput(track, audio, edited), ::align)
            check(single.result?.lines?.single()?.words?.first()?.startMs == 5000L)
            check(!generation.canRestore(audio) && tags.metadata.lyrics == "原标签")
            val draft = generation.generate(track, audio, ::align)
            val xml = checkNotNull(draft.result?.rawTtml)
            check("x-roman" in xml && "ttm:title" in xml && "ttm:agent" in xml)
            check(runCatching { generation.save(track, audio, draft, MetadataLyricsFormat.LRC, false) }.isFailure)
            Files.writeString(lrc, "[00:02]another edit")
            check(runCatching { generation.save(track, audio, draft, MetadataLyricsFormat.TTML, false) }.isFailure)
            check(!generation.canRestore(audio))
            val next = generation.generate(track, audio, ::align)
            generation.save(track, audio, next, MetadataLyricsFormat.TTML, false)
            Files.writeString(ttml, "external edit")
            check(runCatching { generation.restore(track, audio) }.isFailure)
            check(Files.readString(ttml) == "external edit")
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun align(source: LyricsDocument) = source.copy(lines = source.lines.map { line ->
        val start = checkNotNull(line.startMs)
        line.copy(endMs = start + 800, words = listOf(
            LyricWord(start, start + 400, "歌"), LyricWord(start + 400, start + 800, "词"),
        ))
    })

    private class MemoryTags : AudioMetadataStore {
        var metadata = AudioMetadata(lyrics = "原标签")
        override fun read(path: Path) = AudioMetadataSnapshot(path,
            AudioFileRevision(Files.size(path), Files.getLastModifiedTime(path), null), metadata)

        override fun save(original: AudioMetadataSnapshot, edited: AudioMetadata): AudioMetadataSaved {
            check(original.metadata == metadata)
            metadata = edited
            return AudioMetadataSaved(read(original.path))
        }
    }
}

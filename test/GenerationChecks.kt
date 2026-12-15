package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.LyricsGeneration
import dev.gaboron.spwlyrics.application.GenerationDraft
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.codec.alignedTtml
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
            standaloneSecondary()
            partialWordAnchors()
            preserveDistantCues(generation, files, audio)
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

    // Standalone secondary paragraphs are paired by time on import, not by their XML position.
    // Keeping the nodes but losing or swapping their links on the next open is a data loss too.
    private fun standaloneSecondary() {
        val raw = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body><div>
                <p begin="2s">甲</p><p begin="2.8s">乙</p>
                <p begin="2s" ttm:role="x-translation">first</p><p begin="2.8s" ttm:role="x-translation">second</p>
                <p begin="2s" ttm:role="x-roman">jia</p><p begin="2.8s" ttm:role="x-roman">yi</p>
              </div></body>
            </tt>
        """.trimIndent()
        val source = checkNotNull(MetadataLyricsImport.preview(raw))
        fun patch(shift: Long): String {
            val lines = source.lines.map { line ->
                val start = checkNotNull(line.startMs) + shift
                line.copy(startMs = start, endMs = start + 300, words = listOf(LyricWord(start, start + 300, line.text)))
            }
            return alignedTtml(source, source.copy(lines = lines, rawTtml = null))
        }
        val reopened = checkNotNull(MetadataLyricsImport.preview(patch(100)))
        check(reopened.lines.map { Triple(it.text, it.translation, it.romanization) } ==
            listOf(Triple("甲", "first", "jia"), Triple("乙", "second", "yi")))
        check(reopened.lines.map { it.words.single().startMs } == listOf(2_100L, 2_900L))
        // A 600 ms shift steals the next cue; larger shifts move cues outside the pairing tolerance.
        for (shift in listOf(600L, -1_500L, 1_500L)) {
            val failure = runCatching { patch(shift) }.exceptionOrNull()
            check(failure is IllegalArgumentException || failure is IllegalStateException)
            check(listOf("翻译", "音译", "译文").any { it in failure.message.orEmpty() })
            check(source.rawTtml == raw)
        }
    }

    private fun partialWordAnchors() {
        for (time in listOf("begin=\"1.1s\"", "end=\"1.5s\"", "dur=\"400ms\"")) {
            val raw = """
                <tt xmlns="http://www.w3.org/ns/ttml"><body><div>
                  <p begin="1s" end="3s"><span $time>歌</span>词</p>
                </div></body></tt>
            """.trimIndent()
            val source = checkNotNull(MetadataLyricsImport.preview(raw))
            // Neither reader publishes these as complete words. The raw anchor still matters.
            check(source.lines.single().words.isEmpty())
            val failure = runCatching { alignedTtml(source, align(source)) }.exceptionOrNull()
            check(failure is IllegalArgumentException || failure is IllegalStateException)
            check(source.rawTtml == raw)
        }
    }

    private fun preserveDistantCues(generation: LyricsGeneration, files: GenerationFiles, audio: Path) {
        val raw = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body><div>
                <p begin="2s">甲</p>
                <p begin="2s" ttm:role="x-translation">first</p>
                <p begin="12s">乙</p>
              </div></body>
            </tt>
        """.trimIndent()
        val source = checkNotNull(MetadataLyricsImport.preview(raw))
        val draft = GenerationDraft(files.revision(audio), "test", source)
        val result = checkNotNull(generation.generate(audio, draft) { input ->
            input.copy(lines = input.lines.map { cue ->
                val begin = checkNotNull(cue.startMs) + if (cue.text == "甲") 2_000 else 100
                cue.copy(startMs = begin, endMs = begin + 300, words = listOf(LyricWord(begin, begin + 300, cue.text)))
            })
        }.result)
        check(result.lines.first().startMs == source.lines.first().startMs)
        check(result.lines.all { it.words.isNotEmpty() } && result.lines.first().words.first().startMs == 4000L)
        val imported = checkNotNull(MetadataLyricsImport.preview(checkNotNull(result.rawTtml)))
        check(imported.lines.first().translation == "first" && imported.lines.all { it.words.isNotEmpty() })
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

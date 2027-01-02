package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.BatchMetadataOptions
import dev.gaboron.spwlyrics.application.BatchMetadataWriter
import dev.gaboron.spwlyrics.application.LyricsResolver
import dev.gaboron.spwlyrics.application.ResolvedLyrics
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.domain.AudioMetadata
import dev.gaboron.spwlyrics.domain.AudioMetadataField
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.storage.AudioFileRevision
import dev.gaboron.spwlyrics.storage.AudioMetadataSaved
import dev.gaboron.spwlyrics.storage.AudioMetadataSnapshot
import dev.gaboron.spwlyrics.storage.AudioMetadataStore
import java.nio.file.Path
import java.nio.file.attribute.FileTime

internal object BatchMetadataChecks {
    private val resolver = LyricsResolver(emptyList())
    private val candidate = LyricsCandidate(LyricsSource.AMLL, "1", "Matched title", listOf("Artist"))
    private val query = TrackQuery(candidate.title, candidate.artists, album = "", path = "fixture.flac")
    private val document = checkNotNull(MetadataLyricsImport.preview("""
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
          <body><div>
            <p begin="1s" end="3s"><span begin="1s" end="2s">歌</span><span begin="2s" end="3s">词</span><span ttm:role="x-roman">Romanized</span><span ttm:role="x-translation">Translation</span></p>
          </div></body>
        </tt>
    """.trimIndent()))
    private val options = BatchMetadataOptions(fields = emptySet(), lyrics = true, fillMissing = false)
    private val original = setOf(LyricsPart.ORIGINAL)

    @JvmStatic fun main(args: Array<String>) {
        run()
        println("BatchMetadataChecks passed")
    }

    fun run() {
        formatsAndParts()
        missingLyricsAndFillPolicy()
        chorusBatchWriteChecks()
    }

    private fun formatsAndParts() {
        val store = MemoryStore()
        val writer = BatchMetadataWriter(resolver, store)
        fun write(format: MetadataLyricsFormat, parts: Set<LyricsPart>): String {
            writer.write(query, resolved(), options.copy(lyricsFormat = format, lyricsParts = parts))
            return store.metadata.lyrics
        }

        val ttml = checkNotNull(MetadataLyricsImport.preview(write(MetadataLyricsFormat.TTML, original))).lines.single()
        check(ttml.text == "歌词" && ttml.words.size == 2 && ttml.translation == null && ttml.romanization == null)
        check(write(MetadataLyricsFormat.LRC, original + LyricsPart.TRANSLATION) ==
            "[00:01.000]歌词\n[00:01.000]Translation")
        check(write(MetadataLyricsFormat.ENHANCED_LRC, original) ==
            "[00:01.000]<00:01.000>歌<00:02.000>词<00:03.000>")
        check(write(MetadataLyricsFormat.SPL, original + LyricsPart.ROMANIZATION) ==
            "[00:01.000]<00:01.000>歌<00:02.000>词[00:03.000]\n[00:01.000]Romanized")

        val auxiliary = checkNotNull(MetadataLyricsImport.preview(
            write(MetadataLyricsFormat.TTML, setOf(LyricsPart.ROMANIZATION)),
        )).lines.single()
        check(auxiliary.text == "Romanized" && auxiliary.startMs == 1_000L && auxiliary.words.isEmpty())
    }

    private fun missingLyricsAndFillPolicy() {
        val store = MemoryStore(AudioMetadata(lyrics = "Existing lyrics"))
        var refreshes = 0
        val writer = BatchMetadataWriter(resolver, store, afterLyricsSaved = { refreshes++ })
        val spl = options.copy(lyricsFormat = MetadataLyricsFormat.SPL)
        val missingParts = resolved(document.copy(rawTtml = null, lines = listOf(
            LyricLine(1_000L, 3_000L, "歌词"),
            LyricLine(text = "Credit", sourceCredit = true),
        )))

        writer.write(query, resolved(), spl.copy(fillMissing = true))
        writer.write(query, missingParts, spl.copy(lyricsParts = setOf(LyricsPart.TRANSLATION)))
        check(store.saves == 0 && refreshes == 0 && store.metadata.lyrics == "Existing lyrics")

        writer.write(query, missingParts, spl.copy(
            fields = setOf(AudioMetadataField.TITLE), lyricsParts = setOf(LyricsPart.ROMANIZATION),
        ))
        check(store.metadata[AudioMetadataField.TITLE] == "Matched title" && store.metadata.lyrics == "Existing lyrics")
        check(store.saves == 1 && refreshes == 0)

        store.metadata = store.metadata.copy(lyrics = "")
        val noRomanization = resolved(document.copy(rawTtml = null, lines = document.lines.map { it.copy(romanization = null) }))
        writer.write(query, noRomanization, spl.copy(fillMissing = true, lyricsParts = original + LyricsPart.ROMANIZATION))
        check(store.metadata.lyrics == "[00:01.000]<00:01.000>歌<00:02.000>词[00:03.000]" && refreshes == 1)
    }

    private fun chorusBatchWriteChecks() {
        val chorus = TrackChorus(45_000L, 78_500L, LyricsSource.NETEASE, "123")
        val store = MemoryStore()
        val writer = BatchMetadataWriter(resolver, store, resolveChorus = { _, _ -> chorus })
        val chorusOptions = BatchMetadataOptions(fields = setOf(AudioMetadataField.CHORUS), lyrics = false, cover = false, fillMissing = true)

        val msg1 = writer.writeChorusOnly(query, chorusOptions)
        check("已写入副歌点" in msg1 && store.metadata[AudioMetadataField.CHORUS] == "00:45.000 - 01:18.500" && store.saves == 1)

        // fillMissing skips already-populated chorus.
        val msg2 = writer.writeChorusOnly(query, chorusOptions)
        check("无需补充" in msg2 && store.saves == 1)

        // Combined write (title + chorus) writes both in one transaction.
        store.metadata = AudioMetadata()
        writer.write(query, resolved(), BatchMetadataOptions(fields = setOf(AudioMetadataField.TITLE, AudioMetadataField.CHORUS), fillMissing = false))
        check(store.metadata[AudioMetadataField.TITLE] == "Matched title" &&
            store.metadata[AudioMetadataField.CHORUS] == "00:45.000 - 01:18.500")
    }

    private fun resolved(source: LyricsDocument = document) =
        ResolvedLyrics(candidate, source, resolver.selectionKey())

    private class MemoryStore(var metadata: AudioMetadata = AudioMetadata()) : AudioMetadataStore {
        var saves = 0
            private set

        override fun read(path: Path) = AudioMetadataSnapshot(path, AudioFileRevision(0, FileTime.fromMillis(0), null), metadata)

        override fun save(original: AudioMetadataSnapshot, edited: AudioMetadata): AudioMetadataSaved {
            saves++
            metadata = edited
            return AudioMetadataSaved(original.copy(metadata = edited))
        }
    }
}

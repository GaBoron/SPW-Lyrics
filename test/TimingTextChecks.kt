package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.TimingPlayback
import dev.gaboron.spwlyrics.application.TimingPlaybackSnapshot
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.codec.TimingTextFormatting
import dev.gaboron.spwlyrics.codec.TimingWordPreparation
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.domain.AudioMetadata
import dev.gaboron.spwlyrics.domain.EditableLyrics
import dev.gaboron.spwlyrics.domain.TimingCursor
import dev.gaboron.spwlyrics.domain.TimingMark
import dev.gaboron.spwlyrics.domain.TimingSplit
import dev.gaboron.spwlyrics.domain.TimingTextFormat
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorController
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorOperations
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorState
import dev.gaboron.spwlyrics.integration.timingui.LyricsTimingController
import dev.gaboron.spwlyrics.storage.AudioFileRevision
import dev.gaboron.spwlyrics.storage.AudioMetadataSnapshot
import dev.gaboron.spwlyrics.storage.AudioMetadataStore
import java.awt.EventQueue
import java.nio.file.Path
import java.nio.file.attribute.FileTime

internal object TimingTextChecks {
    fun run() {
        tokenization()
        formatting()
        combinedHistory()
    }

    private fun tokenization() {
        val mixed = "it's singing, oh-oh-oh，你好！"
        val expected = mapOf(
            TimingSplit.WHITESPACE to listOf("it's", "singing,", "oh-oh-oh，你好！"),
            TimingSplit.CJK to listOf("it's", "singing,", "oh-", "oh-", "oh，", "你", "好！"),
            TimingSplit.ENGLISH_SYLLABLES to listOf("it's", "sing", "ing,", "oh-", "oh-", "oh，", "你好！"),
        )
        for ((mode, words) in expected) {
            val tokens = TimingWordPreparation.tokens(mixed, mode)
            check(tokens.joinToString("") == mixed)
            check(tokens.filter(String::isNotBlank) == words) { "$mode produced $tokens" }
        }
        check(TimingWordPreparation.tokens("it’s OK !", TimingSplit.ENGLISH_SYLLABLES) == listOf("it’s", " ", "OK !"))
        check(TimingWordPreparation.tokens("Привет你好", TimingSplit.CJK) == listOf("Привет", "你", "好"))
        val spoken = "Beautiful banana chocolate ocean rhythm poem listening queue through real"
        check(TimingWordPreparation.tokens(spoken, TimingSplit.ENGLISH_SYLLABLES).filter(String::isNotBlank) ==
            listOf("Beau", "ti", "ful", "ba", "na", "na", "choco", "late", "o", "cean", "rhy", "thm", "po", "em",
                "lis", "ten", "ing", "queue", "through", "real"))
        val source = TtmlEditCodec.openRaw(ttml("""
            <p begin="1s" end="4s">singing<br/>Oh-oh-oh<span ttm:role="x-translation">translated</span></p>
            <p begin="4s" end="7s"><span begin="5s" end="6s">beautiful</span></p>
        """))
        val prepared = TtmlEditCodec.openRaw(TimingWordPreparation.prepare(source, TimingSplit.ENGLISH_SYLLABLES).raw)
        check(prepared.lines[0].words.map { it.text } == listOf("sing", "ing", "Oh-", "oh-", "oh"))
        check(prepared.lines[0].text == "singing\nOh-oh-oh")
        check(prepared.lines[0].translation == "translated")
        check(prepared.lines[1] == source.lines[1])
    }

    private fun formatting() {
        val base = TtmlEditCodec.openRaw(ttml("""
            <p begin="1s" end="4s" ttm:agent="v1"><span begin="1s" end="2s">i'</span> <span begin="2s" end="3s">m</span> abc,def!next 3.14<br/>line two<span ttm:role="x-translation">keep,this</span><span ttm:role="x-bg">oh,hey</span></p>
            <p begin="4s" end="7s" ttm:agent="v2">you,  too <span begin="5s" end="6s">café<span ttm:role="x-rt">KEEP</span></span> https://example.test/a?b=c,d</p>
        """))
        val capitals = format(base, TimingTextFormat.CAPITALIZE_LINE)
        check(capitals.lines.map { it.text } == listOf("I' m abc,def!next 3.14\nline two", "Oh,hey", "You,  too café https://example.test/a?b=c,d"))
        val english = format(capitals, TimingTextFormat.ENGLISH_PUNCTUATION)
        check(english.lines.map { it.text } == listOf("I'm abc, def! next 3.14\nline two", "Oh, hey", "You, too café https://example.test/a?b=c,d"))
        check(english.lines[0].translation == "keep,this")
        check(english.lines[0].words.map { it.start to it.end } == base.lines[0].words.map { it.start to it.end })
        check(english.lines[2].words.single().hasMarkup && "KEEP" in english.raw)
        check(TimingTextFormatting.format(english, TimingTextFormat.ENGLISH_PUNCTUATION).raw == english.raw)
        val wide = format(english, TimingTextFormat.FULLWIDTH_PUNCTUATION)
        check(wide.lines[1].text == "Oh， hey")
        check(wide.lines[0].text.startsWith("I＇m abc， def！"))
        check(format(wide, TimingTextFormat.HALFWIDTH_PUNCTUATION).lines == english.lines)
    }

    private fun combinedHistory() {
        val raw = "[00:01.000]hello\n[00:04.000]singing,oh"
        val preview = checkNotNull(MetadataLyricsImport.preview(raw))
        val draft = AudioMetadata(lyrics = raw)
        val path = Path.of("timing-test.mp3")
        val loaded = AudioMetadataSnapshot(path, AudioFileRevision(0, FileTime.fromMillis(0), null), draft)
        val editor = MetadataEditorController(object : AudioMetadataStore {
            override fun read(path: Path) = error("No file reads")
            override fun save(original: AudioMetadataSnapshot, edited: AudioMetadata) = error("No file writes")
        }, object : MetadataEditorOperations {
            override fun currentAudioPath() = null
            override fun chooseAudioFile() = null
            override fun chooseLyricsFile() = null
            override fun chooseCoverFile() = null
            override fun afterSave(snapshot: AudioMetadataSnapshot, lyricsChanged: Boolean) = Unit
            override fun openSearch(query: TrackQuery) = Unit
        }, initialState = MetadataEditorState(loaded = loaded, draft = draft, preview = preview,
            structured = TtmlEditCodec.open(preview)))
        val timing = LyricsTimingController(editor, object : TimingPlayback {
            override fun read(expectedPath: Path) = TimingPlaybackSnapshot("test", path.toString(), 1100, 9000, false, 1f)
            override fun pauseForCalibration() = Unit
            override fun play(expectedPath: Path) = Unit
            override fun pause(expectedPath: Path) = Unit
            override fun seek(expectedPath: Path, positionMs: Long) = Unit
            override fun rate(expectedPath: Path, value: Float) = Unit
            override fun restoreRate(value: Float) = Unit
        })
        try {
            EventQueue.invokeAndWait { timing.prepare(TimingSplit.ENGLISH_SYLLABLES) }
            awaitEditor { !editor.state.busy && timing.state.canUndo }
            EventQueue.invokeAndWait {
                check(timing.state.lines[0].words.map { it.text } == listOf("hel", "lo"))
                timing.poll()
                timing.choose(TimingCursor(0, 0))
                timing.click(TimingMark.START)
                timing.format(TimingTextFormat.CAPITALIZE_LINE)
            }
            awaitEditor { !editor.state.busy && timing.state.lines[0].text == "Hello" }
            EventQueue.invokeAndWait {
                val recorded = timing.state.lines[0].words[0].start
                timing.undo()
                check(timing.state.lines[0].text == "hello" && timing.state.lines[0].words[0].start == recorded)
                timing.undo()
                check(timing.state.lines[0].words[0].start != recorded)
                timing.undo()
                check(timing.state.lines.all { it.words.isEmpty() })
                check(!timing.state.canUndo && timing.state.canRedo && editor.state.draft.lyrics == raw)
                repeat(3) { timing.undo(redoing = true) }
                check(timing.state.lines[0].text == "Hello" && timing.state.lines[0].words[0].start == recorded)
                check(!timing.state.canRedo)
            }
        } finally {
            EventQueue.invokeAndWait { timing.close(); editor.close() }
        }
    }

    private fun awaitEditor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (System.nanoTime() < deadline) {
            var done = false
            EventQueue.invokeAndWait { done = condition() }
            if (done) return
            Thread.sleep(10)
        }
        error("Timing editor did not reach the expected draft")
    }

    private fun format(base: EditableLyrics, format: TimingTextFormat) =
        TtmlEditCodec.openRaw(TimingTextFormatting.format(base, format).raw)

    private fun ttml(rows: String) = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body><div>${rows.trim()}</div></body></tt>"""
}

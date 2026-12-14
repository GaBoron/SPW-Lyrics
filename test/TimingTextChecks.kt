package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.TimingPlayback
import dev.gaboron.spwlyrics.application.TimingPlaybackSnapshot
import dev.gaboron.spwlyrics.codec.TimingPronunciation
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.codec.LyricEditTime
import dev.gaboron.spwlyrics.codec.MetadataLyricsExport
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.TimingTextFormatting
import dev.gaboron.spwlyrics.codec.TimingWordAlignment
import dev.gaboron.spwlyrics.codec.TimingWordPreparation
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.domain.AudioMetadata
import dev.gaboron.spwlyrics.domain.AudioMetadataField
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.EditableLyrics
import dev.gaboron.spwlyrics.domain.TimingCursor
import dev.gaboron.spwlyrics.domain.TimingCommand
import dev.gaboron.spwlyrics.domain.TimingMark
import dev.gaboron.spwlyrics.domain.TimingShortcut
import dev.gaboron.spwlyrics.domain.TimingSplit
import dev.gaboron.spwlyrics.domain.TimingTextFormat
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorController
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorOperations
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorState
import dev.gaboron.spwlyrics.integration.timingui.LyricsTimingController
import dev.gaboron.spwlyrics.integration.timingui.TimingKeyboard
import dev.gaboron.spwlyrics.storage.AudioFileRevision
import dev.gaboron.spwlyrics.storage.AudioMetadataSnapshot
import dev.gaboron.spwlyrics.storage.AudioMetadataStore
import java.awt.EventQueue
import java.awt.Canvas
import java.awt.event.KeyEvent
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.text.Normalizer

internal object TimingTextChecks {
    fun run() {
        tokenization()
        enhancedLrcResplitting()
        mixedTtmlResplitting()
        formatting()
        combinedHistory()
        importTimingDraft()
        pronunciationBoundaries()
        pronunciationCaptureAndSeekKeys()
    }

    private fun tokenization() {
        val mixed = "it's singing, oh-oh-oh，你好！"
        val expected = mapOf(
            TimingSplit.WHITESPACE to listOf("it's", "singing,", "oh-oh-oh，你好！"),
            TimingSplit.CJK to listOf("it's", "singing,", "oh-", "oh-", "oh，", "你", "好！"),
            TimingSplit.PRONUNCIATION to listOf("it's", "sing", "ing,", "oh-", "oh-", "oh，", "你", "好！"),
        )
        for ((mode, words) in expected) {
            val tokens = TimingWordPreparation.tokens(mixed, mode)
            check(tokens.joinToString("") == mixed)
            check(tokens.filter(String::isNotBlank) == words) { "$mode produced $tokens" }
        }
        check(TimingWordPreparation.tokens("it’s OK !", TimingSplit.PRONUNCIATION) == listOf("it’s", " ", "OK !"))
        check(TimingWordPreparation.tokens("Привет你好", TimingSplit.CJK) == listOf("Привет", "你", "好"))
        val spoken = "Beautiful banana chocolate ocean rhythm poem listening queue through real"
        check(TimingWordPreparation.tokens(spoken, TimingSplit.PRONUNCIATION).filter(String::isNotBlank) ==
            listOf("Beau", "ti", "ful", "ba", "na", "na", "choco", "late", "o", "cean", "rhy", "thm", "po", "em",
                "lis", "ten", "ing", "queue", "through", "real"))
        val source = TtmlEditCodec.openRaw(ttml("""
            <p begin="1s" end="4s">singing<br/>Oh-oh-oh<span ttm:role="x-translation">translated</span></p>
            <p begin="4s" end="7s"><span begin="5s" end="6s">beautiful</span></p>
        """))
        val prepared = TtmlEditCodec.openRaw(TimingWordPreparation.prepare(source, TimingSplit.PRONUNCIATION).raw)
        check(prepared.lines[0].words.map { it.text } == listOf("sing", "ing", "Oh-", "oh-", "oh"))
        check(prepared.lines[0].text == "singing\nOh-oh-oh")
        check(prepared.lines[0].translation == "translated")
        check(prepared.lines[1].words.map { it.text } == listOf("beau", "ti", "ful"))
    }

    private fun enhancedLrcResplitting() {
        val raw = """
            [ti:Timing test]
            [00:44.44]I'm [00:44.63]coming [00:44.80]home [00:45.40]I'm [00:45.66]moving [00:46.33]on [00:47.50]
            [00:44.44]译文仍然保留[00:47.50]
        """.trimIndent()
        val base = TtmlEditCodec.open(checkNotNull(MetadataLyricsImport.preview(raw)))
        val original = base.lines.single()
        val english = TtmlEditCodec.openRaw(TimingWordPreparation.prepare(base, TimingSplit.PRONUNCIATION).raw)
        val row = english.lines.single()
        check(row.words.map { it.text } == listOf("I'm", "com", "ing", "home", "I'm", "mov", "ing", "on")) {
            "Timed enhanced LRC produced ${row.words.map { it.text }}"
        }
        check(row.text == original.text && row.translation == original.translation)
        check(row.words[1].start == original.words[1].start && row.words[2].end == original.words[1].end)
        check(row.words[1].end == row.words[2].start)
        check(LyricEditTime.parse(row.words[1].end) in 44_631L..44_799L)
        check(row.words[4].start == original.words[3].start && row.words.last().end == original.words.last().end)
        val exported = MetadataLyricsExport.encode(checkNotNull(MetadataLyricsImport.preview(english.raw)), MetadataLyricsFormat.ENHANCED_LRC)
        val reloaded = checkNotNull(MetadataLyricsImport.preview(exported)).lines.single()
        check(reloaded.text == original.text && reloaded.translation == original.translation)
        check(reloaded.words.map { it.text.trimEnd() } == row.words.map { it.text })
        val whitespace = TtmlEditCodec.openRaw(TimingWordPreparation.prepare(english, TimingSplit.WHITESPACE).raw)
        check(whitespace.lines.single().words.map { it.text } == listOf("I'm", "coming", "home", "I'm", "moving", "on"))
        check(whitespace.lines.single().words[1].start == original.words[1].start)
        check(whitespace.lines.single().words[1].end == original.words[1].end)
        check(TimingWordPreparation.prepare(whitespace, TimingSplit.WHITESPACE).raw == whitespace.raw)
    }

    private fun mixedTtmlResplitting() {
        val original = TtmlEditCodec.openRaw(ttml("""
            <p begin="1s" end="6s">前 <span begin="2s" end="3s">已</span>知<![CDATA[ 后半句🧑‍🎤末尾]]><span ttm:role="x-translation">untouched</span></p>
            <p begin="6s" end="9s"><span begin="6s" end="7s" xml:id="styled" style="x">保留<span ttm:role="x-rt">ruby</span></span> 后面还有字</p>
        """))
        val expected = listOf("前 已知 后半句🧑‍🎤末尾", "保留 后面还有字")
        for (mode in listOf(TimingSplit.WHITESPACE, TimingSplit.CJK)) {
            val result = TtmlEditCodec.openRaw(TimingWordPreparation.prepare(original, mode).raw)
            check(result.lines.map { it.text } == expected)
            check(result.lines[0].words.last().text.endsWith("尾"))
            check(result.lines[0].translation == "untouched")
            check(result.lines[1].words.first().hasMarkup && "xml:id=\"styled\"" in result.raw)
            check(result.lines[1].words.last().text.endsWith("字"))
            check(checkNotNull(MetadataLyricsImport.preview(result.raw)).lines.first().text == expected.first())
        }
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

    private fun importTimingDraft() {
        val raw = "[00:01.00]original"
        val replacement = checkNotNull(MetadataLyricsImport.preview("[00:03.00]new line"))
        var accept: ((LyricsDocument) -> Unit)? = null
        withTiming(raw, search = { query, apply ->
            check(query.path == "timing-test.mp3")
            accept = apply
        }) { editor, timing, _ ->
            EventQueue.invokeAndWait {
                editor.field(AudioMetadataField.TITLE, "keep")
                timing.searchTimingLyrics()
                checkNotNull(accept)(replacement)
                check(timing.state.lines.single().text == "new line" && timing.state.canUndo)
                check(editor.state.draft[AudioMetadataField.TITLE] == "keep")
                timing.undo()
                check(editor.state.draft.lyrics == raw)
            }
            awaitEditor { !editor.state.validating }
            EventQueue.invokeAndWait {
                timing.searchTimingLyrics()
                editor.lyrics("[00:04.00]later edit")
                checkNotNull(accept)(replacement)
                check(editor.state.draft.lyrics == "[00:04.00]later edit")
            }
        }
    }

    private fun combinedHistory() {
        val raw = "[00:01.000]hello\n[00:04.000]singing,oh"
        withTiming(raw) { editor, timing, _ ->
            EventQueue.invokeAndWait { timing.prepare(TimingSplit.PRONUNCIATION) }
            awaitEditor { !editor.state.busy && timing.state.canUndo }
            EventQueue.invokeAndWait { timing.prepare(TimingSplit.WHITESPACE) }
            awaitEditor { !editor.state.busy && timing.state.lines[0].words.map { it.text } == listOf("hello") }
            EventQueue.invokeAndWait {
                timing.undo()
                check(timing.state.lines[0].words.map { it.text } == listOf("hel", "lo"))
                timing.undo(redoing = true)
                check(timing.state.lines[0].words.map { it.text } == listOf("hello"))
                timing.undo()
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
        }
    }

    private fun pronunciationBoundaries() {
        val text = "私は今日歌う。"
        val raw = ttml("""
            <p begin="1s" end="3s" xml:lang="ja-JP">$text<span ttm:role="x-translation">翻译</span></p>
            <p begin="4s" end="6s" xml:lang="zh">你好</p>
            <p begin="7s" end="9s"><span begin="7s" end="8s">今</span><span begin="8s" end="9s">日</span></p>
        """)
        val original = TtmlEditCodec.openRaw(raw)
        check(TimingPronunciation.likelyJapanese(original.lines))
        check(!TimingPronunciation.isJapanese(original.lines[1], songIsJapanese = true))
        val pieces = TimingPronunciation.pieces(text)
        check(pieces.mapNotNull { it.reading } == listOf("watashi", "wa", "kyou", "uta", "u"))
        check(pieces.all { text.startsWith(it.text, it.start) })
        val prepared = TtmlEditCodec.openRaw(TimingWordPreparation.prepare(original, TimingSplit.PRONUNCIATION, onlyUntimed = true).raw)
        val first = prepared.lines.first()
        check(first.words.map { it.text } == listOf("私", "は", "今日", "歌", "う。"))
        check(first.text == text && first.translation == "翻译" && first.romanization.isEmpty())
        check(prepared.lines[1].words.map { it.text } == listOf("你", "好"))
        check(prepared.lines.last() == original.lines.last())
        val alignment = checkNotNull(TimingWordAlignment.from(first))
        check(TimingPronunciation.wordReadings(alignment.ranges, pieces) == listOf("watashi", "wa", "kyou", "uta", "u"))
        val ambiguous = checkNotNull(TimingWordAlignment.from(prepared.lines.last()))
        check(TimingPronunciation.wordReadings(ambiguous.ranges, TimingPronunciation.pieces("今日", useJapanese = true)) == listOf(null, null))
        val verb = TimingPronunciation.pieces("食べる")
        check(TimingPronunciation.wordReadings(listOf(0..0, 1..2), verb) == listOf("ta", "be ru"))
        val repeated = TtmlEditCodec.openRaw(ttml("""<p begin="1s" end="3s">夢 <span begin="2s" end="3s">夢</span></p>"""))
        val repeatedAlignment = checkNotNull(TimingWordAlignment.from(repeated.lines.single()))
        check(repeatedAlignment.ranges == listOf(2..2) && repeatedAlignment.gaps.first() == "夢 ")

        val mixed = "歌ってbeautiful사랑해"
        val mixedPieces = TimingPronunciation.pieces(mixed)
        check(mixedPieces.map { it.text } == listOf("歌", "って", "beau", "ti", "ful", "사", "랑", "해")) { mixedPieces }
        check(mixedPieces.map { it.reading } == listOf("uta", "tte", null, null, null, "sa", "rang", "hae"))
        check(mixedPieces.all { mixed.startsWith(it.text, it.start) })
        val korean = TimingPronunciation.pieces("한국어 같이 국물")
        check(korean.mapNotNull { it.reading } == listOf("han", "gu", "geo", "ga", "chi", "gung", "mul"))
        val decomposed = Normalizer.normalize("사랑해", Normalizer.Form.NFD)
        val decomposedPieces = TimingPronunciation.pieces(decomposed)
        check(decomposedPieces.joinToString("") { it.text } == decomposed)
        check(decomposedPieces.map { it.reading } == listOf("sa", "rang", "hae"))
        val kana = TimingPronunciation.pieces("きょう コーヒー")
        check(kana.filter { it.reading != null }.map { it.text to it.reading } ==
            listOf("きょ" to "kyo", "う" to "u", "コー" to "koo", "ヒー" to "hii"))
        val unknownHan = TimingPronunciation.pieces("龘靐", useJapanese = true)
        check(unknownHan.map { it.text to it.reading } == listOf("龘" to null, "靐" to null))
        val partialHan = TimingPronunciation.pieces("今日龘靐", useJapanese = true)
        check(partialHan.first().text == "今日" && partialHan.first().reading == "kyou")
        check(partialHan.drop(1).map { it.text } == listOf("龘靐"))
        val supplementary = TimingPronunciation.pieces("𠮷𡈽", useJapanese = true)
        check(supplementary.map { it.text } == listOf("𠮷", "𡈽"))
    }

    private fun pronunciationCaptureAndSeekKeys() {
        withTiming("[00:01.000]夢を歌う\n[00:04.000]사랑해") { editor, timing, playback ->
            EventQueue.invokeAndWait {
                timing.poll()
                val row = timing.state.lines.first()
                timing.preparePronunciationAt(row, row.text.lastIndexOf("う"))
            }
            awaitEditor { !editor.state.busy && timing.state.canUndo }
            EventQueue.invokeAndWait {
                val (first, second) = timing.state.lines
                check(second.words.map { it.text } == listOf("사", "랑", "해"))
                check(timing.state.cursor == TimingCursor(first.id, first.words.lastIndex))
                timing.click(TimingMark.CONNECT)
                check(timing.state.cursor == TimingCursor(second.id, 0))
                check(timing.state.lines[1].words.first().start == LyricEditTime.format(playback.position))

                val keyboard = TimingKeyboard(timing)
                val component = Canvas()
                fun send(id: Int, code: Int, modifiers: Int = 0) =
                    keyboard.event(KeyEvent(component, id, 0, modifiers, code, KeyEvent.CHAR_UNDEFINED))

                val controls = timing.controls.copy(stepMs = 250)
                check(runCatching { controls.bind(TimingCommand.FORWARD, controls.shortcut(TimingCommand.REWIND)) }.isFailure)
                timing.changeControls(controls.bind(TimingCommand.FORWARD, TimingShortcut(KeyEvent.VK_K, ctrl = true)))
                check(!send(KeyEvent.KEY_PRESSED, KeyEvent.VK_RIGHT))
                check(send(KeyEvent.KEY_PRESSED, KeyEvent.VK_LEFT))
                check(send(KeyEvent.KEY_PRESSED, KeyEvent.VK_LEFT))
                check(send(KeyEvent.KEY_RELEASED, KeyEvent.VK_LEFT))
                check(playback.seeks == listOf(850L))
                check(send(KeyEvent.KEY_PRESSED, KeyEvent.VK_K, KeyEvent.CTRL_DOWN_MASK))
                check(send(KeyEvent.KEY_RELEASED, KeyEvent.VK_K))
                check(playback.seeks == listOf(850L, 1100L))
                playback.position = 8900L
                timing.seekStep(forward = true)
                check(playback.seeks.last() == 9000L)
            }
        }
    }

    private fun withTiming(
        raw: String,
        search: (TrackQuery, (LyricsDocument) -> Unit) -> Unit = { _, _ -> },
        run: (MetadataEditorController, LyricsTimingController, TestPlayback) -> Unit,
    ) {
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
        val playback = TestPlayback()
        val timing = LyricsTimingController(editor, playback, searchLyrics = search)
        try {
            run(editor, timing, playback)
        } finally {
            EventQueue.invokeAndWait { timing.close(); editor.close() }
        }
    }

    private class TestPlayback : TimingPlayback {
        var position = 1100L
        val seeks = mutableListOf<Long>()
        override fun read(expectedPath: Path) = TimingPlaybackSnapshot("test", expectedPath.toString(), position, 9000, false, 1f)
        override fun pauseForCalibration() = Unit
        override fun play(expectedPath: Path) = Unit
        override fun pause(expectedPath: Path) = Unit
        override fun seek(expectedPath: Path, positionMs: Long) {
            position = positionMs
            seeks += positionMs
        }
        override fun rate(expectedPath: Path, value: Float) = Unit
        override fun restoreRate(value: Float) = Unit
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

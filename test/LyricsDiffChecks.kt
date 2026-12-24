package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.codec.LrcCodec
import dev.gaboron.spwlyrics.codec.MetadataLyricsExport
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.MetadataLyricsImport
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.codec.TtmlVocalParts
import dev.gaboron.spwlyrics.domain.LyricDiffKind
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDiff
import dev.gaboron.spwlyrics.domain.LyricsDiffSection
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TextDiffOp
import dev.gaboron.spwlyrics.domain.WordChangeOp
import dev.gaboron.spwlyrics.domain.WordTimingDiffKind

internal object LyricsDiffChecks {
    fun run() {
        crossFormatEquivalence()
        agentNormalizationAndSourceCredit()
        addRemoveAndModifyPairing()
        inlineTextDiff()
        timingAndVoiceChanges()
        wordTimingDiffs()
        hunkContextFolding()
        lossyExportSemanticDiff()
        nullDocumentsAndLargeInput()
    }

    private fun crossFormatEquivalence() {
        val lrc = """
            [00:01.00]第一句歌词
            [00:05.50]Second line here
        """.trimIndent()
        val lrcDoc = LrcCodec.parse(lrc, LyricsSource.LOCAL)
        val ttml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml">
              <body>
                <div>
                  <p begin="00:01.000" end="00:05.500">第一句歌词</p>
                  <p begin="00:05.500">Second line here</p>
                </div>
              </body>
            </tt>
        """.trimIndent()
        val ttmlDoc = TtmlCodec().parse(ttml, LyricsSource.LOCAL)
        val diff = LyricsDiff.compare(lrcDoc, ttmlDoc)
        check(!diff.hasChanges) { "Equivalent LRC and TTML should have zero semantic diff, got ${diff.summary}" }
        check(diff.summary.unchangedCount == 2)
    }

    private fun agentNormalizationAndSourceCredit() {
        val oldDoc = LyricsDocument(
            LyricsSource.LOCAL,
            LyricsFormat.TTML,
            listOf(
                LyricLine(startMs = 1000, text = "Main line", agent = "v1"),
                LyricLine(startMs = 3000, text = "Duet line", agent = "v2"),
                LyricLine(startMs = 9000, text = "Source: https://example.com/old", sourceCredit = true),
            ),
        )
        val newDoc = LyricsDocument(
            LyricsSource.AMLL,
            LyricsFormat.TTML,
            listOf(
                LyricLine(startMs = 1000, text = "Main line", agent = "singer_a"),
                LyricLine(startMs = 3000, text = "Duet line", agent = "singer_b"),
                LyricLine(startMs = 9000, text = "Source: https://example.com/new", sourceCredit = true),
            ),
        )
        val diff = LyricsDiff.compare(oldDoc, newDoc, oldMainAgent = "v1", newMainAgent = "singer_a")
        check(!diff.hasChanges) { "Normalized agent IDs and sourceCredit lines must not produce diffs" }
    }

    private fun addRemoveAndModifyPairing() {
        val oldLines = listOf(
            LyricLine(startMs = 1000, text = "Intro line"),
            LyricLine(startMs = 4000, text = "夜空中最亮的星"),
            LyricLine(startMs = 8000, text = "Removed line"),
            LyricLine(startMs = 12000, text = "Outro line"),
        )
        val newLines = listOf(
            LyricLine(startMs = 1000, text = "Intro line"),
            LyricLine(startMs = 4000, text = "夜空中最亮的那颗星", translation = "The brightest star"),
            LyricLine(startMs = 10000, text = "Brand new line"),
            LyricLine(startMs = 12000, text = "Outro line"),
        )
        val diff = LyricsDiff.compareLines(oldLines, newLines)
        check(diff.summary.unchangedCount == 2)
        check(diff.summary.modifiedCount == 1)
        check(diff.summary.addedCount == 1)
        check(diff.summary.removedCount == 1)
        check(diff.summary.textChangedCount == 1)
        check(diff.summary.translationChangedCount == 1)

        val modified = diff.entries.single { it.kind == LyricDiffKind.MODIFIED }
        check(modified.textSpans.any { it.op == TextDiffOp.ADDED && it.text == "那颗" }) {
            "Expected inline addition for 那颗, got ${modified.textSpans}"
        }
        check(modified.translationDiff?.oldValue == null && modified.translationDiff?.newValue == "The brightest star")
    }

    private fun inlineTextDiff() {
        val latin = LyricsDiff.diffText("Hello old world", "Hello new world")
        check(latin.any { it.op == TextDiffOp.EQUAL && it.text == "Hello " })
        check(latin.any { it.op == TextDiffOp.REMOVED && it.text == "old" })
        check(latin.any { it.op == TextDiffOp.ADDED && it.text == "new" })
        check(latin.any { it.op == TextDiffOp.EQUAL && it.text == " world" })
    }

    private fun timingAndVoiceChanges() {
        val oldLines = listOf(
            LyricLine(startMs = 1000, endMs = 3000, text = "Same text", agent = "v1", background = false),
        )
        val newLines = listOf(
            LyricLine(startMs = 1200, endMs = 3500, text = "Same text", agent = "v2", background = true),
        )
        val diff = LyricsDiff.compareLines(oldLines, newLines, oldMainAgent = "v1", newMainAgent = "v1")
        val entry = diff.entries.single()
        check(entry.kind == LyricDiffKind.MODIFIED)
        check(!entry.textChanged)
        check(entry.startChanged && entry.endChanged)
        check(entry.voiceChanged && entry.backgroundChanged)
        check(diff.summary.timingChangedCount == 1 && diff.summary.voiceChangedCount == 1)
    }

    private fun wordTimingDiffs() {
        val baseWords = listOf(
            LyricWord(1000, 1500, "你"),
            LyricWord(1500, 2000, "好"),
        )
        val shiftedWords = listOf(
            LyricWord(1200, 1700, "你"),
            LyricWord(1700, 2200, "好"),
        )
        val tweakedWords = listOf(
            LyricWord(1000, 1600, "你"),
            LyricWord(1600, 2100, "好"),
        )

        val uniform = LyricsDiff.compareLines(
            listOf(LyricLine(startMs = 1000, text = "你好", words = baseWords)),
            listOf(LyricLine(startMs = 1200, text = "你好", words = shiftedWords)),
        ).entries.single()
        check(uniform.wordTimingDiff.kind == WordTimingDiffKind.UNIFORM_SHIFT)
        check(uniform.wordTimingDiff.uniformDeltaMs == 200L)

        val changed = LyricsDiff.compareLines(
            listOf(LyricLine(startMs = 1000, text = "你好", words = baseWords)),
            listOf(LyricLine(startMs = 1000, text = "你好", words = tweakedWords)),
        ).entries.single()
        check(changed.wordTimingDiff.kind == WordTimingDiffKind.CHANGED)
        check(changed.wordTimingDiff.changes.size == 2)
        check(changed.wordTimingDiff.changes[0].op == WordChangeOp.TIMING)
        check(changed.wordTimingDiff.changes[0].startDeltaMs == 0L)
        check(changed.wordTimingDiff.changes[0].endDeltaMs == 100L)

        // Inserting one word must align subsequent unchanged words instead of cascading diffs.
        val inserted = LyricsDiff.compareLines(
            listOf(LyricLine(startMs = 1000, text = "你好", words = baseWords)),
            listOf(
                LyricLine(
                    startMs = 800,
                    text = "啊你好",
                    words = listOf(LyricWord(800, 1000, "啊")) + baseWords,
                ),
            ),
        ).entries.single()
        check(inserted.wordTimingDiff.changes.size == 1) { "Expected only inserted word, got ${inserted.wordTimingDiff.changes}" }
        check(inserted.wordTimingDiff.changes.single().op == WordChangeOp.ADDED)
        check(inserted.wordTimingDiff.changes.single().newWord == "啊")

        val replaced = LyricsDiff.compareLines(
            listOf(LyricLine(startMs = 1000, text = "你好世界", words = baseWords + listOf(LyricWord(2000, 2500, "世"), LyricWord(2500, 3000, "界")))),
            listOf(LyricLine(startMs = 1000, text = "你呀世界", words = listOf(LyricWord(1000, 1500, "你"), LyricWord(1500, 2000, "呀"), LyricWord(2000, 2500, "世"), LyricWord(2500, 3000, "界")))),
        ).entries.single()
        check(replaced.wordTimingDiff.changes.single().op == WordChangeOp.TEXT_AND_TIMING)
        check(replaced.wordTimingDiff.changes.single().oldWord == "好")
        check(replaced.wordTimingDiff.changes.single().newWord == "呀")

        val added = LyricsDiff.compareLines(
            listOf(LyricLine(startMs = 1000, text = "你好")),
            listOf(LyricLine(startMs = 1000, text = "你好", words = baseWords)),
        ).entries.single()
        check(added.wordTimingDiff.kind == WordTimingDiffKind.ADDED)
        check(added.wordTimingDiff.newWordCount == 2)

        val removed = LyricsDiff.compareLines(
            listOf(LyricLine(startMs = 1000, text = "你好", words = baseWords)),
            listOf(LyricLine(startMs = 1000, text = "你好")),
        ).entries.single()
        check(removed.wordTimingDiff.kind == WordTimingDiffKind.REMOVED)
        check(removed.wordTimingDiff.oldWordCount == 2)
    }

    private fun hunkContextFolding() {
        val oldLines = (1..20).map { LyricLine(startMs = it * 1000L, text = "Line $it") }
        val newLines = oldLines.toMutableList().apply {
            this[1] = this[1].copy(text = "Line 2 edited")
            this[18] = this[18].copy(text = "Line 19 edited")
        }
        val diff = LyricsDiff.compareLines(oldLines, newLines, contextLines = 2)
        val hunks = diff.sections.filterIsInstance<LyricsDiffSection.Hunk>()
        val gaps = diff.sections.filterIsInstance<LyricsDiffSection.Gap>()
        check(hunks.size == 2) { "Expected 2 hunks, got ${hunks.size}" }
        check(gaps.size == 1) { "Expected 1 middle gap, got ${gaps.size}" }
        check(hunks[0].hunk.oldStart == 1 && hunks[0].hunk.oldCount == 4)
        check(hunks[1].hunk.oldStart == 17 && hunks[1].hunk.oldCount == 4)
    }

    private fun lossyExportSemanticDiff() {
        val ttmlDoc = LyricsDocument(
            LyricsSource.LOCAL,
            LyricsFormat.TTML,
            listOf(
                LyricLine(
                    startMs = 1000,
                    endMs = 2000,
                    text = "你好",
                    words = listOf(LyricWord(1000, 1500, "你"), LyricWord(1500, 2000, "好")),
                    agent = "v2",
                    background = true,
                ),
            ),
        )
        val lrcText = MetadataLyricsExport.encode(ttmlDoc, MetadataLyricsFormat.LRC)
        val reparsed = MetadataLyricsImport.preview(lrcText)
        val diff = LyricsDiff.compare(ttmlDoc, reparsed, oldMainAgent = TtmlVocalParts.mainAgent(ttmlDoc), newMainAgent = "v1")
        val entry = diff.entries.single()
        check(entry.kind == LyricDiffKind.MODIFIED)
        check(!entry.textChanged)
        check(entry.voiceChanged)
        check(entry.backgroundChanged)
        check(entry.wordTimingDiff.kind == WordTimingDiffKind.REMOVED)
    }

    private fun nullDocumentsAndLargeInput() {
        val doc = LyricsDocument(LyricsSource.LOCAL, LyricsFormat.LRC, listOf(LyricLine(startMs = 1000, text = "Only line")))
        check(LyricsDiff.compare(null, doc).summary.addedCount == 1)
        check(LyricsDiff.compare(doc, null).summary.removedCount == 1)
        check(!LyricsDiff.compare(null, null).hasChanges)

        val largeOld = (1..600).map { LyricLine(startMs = it * 1000L, text = "Verse $it") }
        val largeNew = largeOld.toMutableList().apply { this[300] = this[300].copy(text = "Verse 301 modified") }
        val largeDiff = LyricsDiff.compareLines(largeOld, largeNew)
        check(largeDiff.summary.modifiedCount == 1 && largeDiff.summary.unchangedCount == 599)
    }
}

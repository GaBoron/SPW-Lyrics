package com.spw.lyrics.timing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LyricsFormattersTest {
    @Test
    fun `sanitizeMonotonic enforces non-decreasing timestamps`() {
        val broken = AlignedLyricsDocument(
            lines = listOf(
                AlignedLyricsLine(
                    startMs = 1000L,
                    endMs = 1500L,
                    cells = listOf(
                        WordCell(1200L, 1100L, "A"),
                        WordCell(900L, 1600L, "B")
                    )
                )
            )
        )
        val fixed = LyricsFormatters.sanitizeMonotonic(broken)
        val cells = fixed.lines.single().cells
        assertEquals(1200L, cells[0].startMs)
        assertEquals(1200L, cells[0].endMs)
        assertEquals(1200L, cells[1].startMs)
        assertEquals(1600L, cells[1].endMs)
        assertEquals(1600L, fixed.lines.single().endMs)
    }

    @Test
    fun `emits valid SPL, enhanced LRC, embedded, and TTML round-tripped as WORD_SYNCED`() {
        val raw = """
            [ti:Test & <Song>]
            [ar:Tester]
            [00:01.00]作词：Author
            [00:03.00]Hello world こんにちは
            [00:03.00]你好世界
            [00:07.00]
        """.trimIndent()
        val parsed = LyricsClassifier.parseLineSyncedToIr(raw)
        val timed = SyntheticTimingPoc.synthesizeEvenWordTiming(parsed)

        val spl = LyricsFormatters.emit(timed, LyricsExportFormat.SPL)
        assertTrue(spl.contains("[ti:Test & <Song>]"))
        assertTrue(spl.contains("[00:01.000]作词：Author"))
        assertTrue(spl.contains("<00:07.000>"))
        assertEquals(LyricsCategory.WORD_SYNCED, LyricsClassifier.classify(spl).category)

        val lrcAngle = LyricsFormatters.emit(timed, LyricsExportFormat.ENHANCED_LRC_ANGLE)
        assertTrue(lrcAngle.contains("<00:07.00>"))
        assertEquals(LyricsCategory.WORD_SYNCED, LyricsClassifier.classify(lrcAngle).category)

        val lrcBracket = LyricsFormatters.emit(timed, LyricsExportFormat.ENHANCED_LRC_BRACKET)
        assertTrue(lrcBracket.contains("[00:07.00]"))
        assertEquals(LyricsCategory.WORD_SYNCED, LyricsClassifier.classify(lrcBracket).category)

        val ttml = LyricsFormatters.emit(timed, LyricsExportFormat.TTML)
        assertTrue(ttml.contains("xml:space=\"preserve\""))
        assertTrue(ttml.contains("Test &amp; &lt;Song&gt;"))
        assertTrue(ttml.contains("ttm:role=\"x-translation\""))
        assertEquals(LyricsCategory.WORD_SYNCED, LyricsClassifier.classify(ttml).category)

        val embeddedTtml = LyricsFormatters.emit(timed, LyricsExportFormat.EMBEDDED_TTML)
        assertEquals(ttml, embeddedTtml)
        assertTrue(LyricsExportFormat.EMBEDDED_TTML.isEmbedded)
    }

    @Test
    fun `tokenizes CJK, Japanese kana with small kana, and English words accurately`() {
        val tokens = SyntheticTimingPoc.tokenizeLine("しゃべりながらHello, 世界！")
        assertEquals(listOf("しゃ", "べ", "り", "な", "が", "ら", "Hello, ", "世", "界！"), tokens)
    }

    @Test
    fun `resolves ExportFormatOption preference values and in-place target`() {
        assertEquals(ExportFormatOption.IN_PLACE, ExportFormatOption.fromPrefValue(null))
        assertEquals(ExportFormatOption.IN_PLACE, ExportFormatOption.fromPrefValue("unknown"))
        assertEquals(ExportFormatOption.TTML, ExportFormatOption.fromPrefValue("ttml"))
        assertEquals(LyricsExportFormat.SPL, ExportFormatOption.IN_PLACE.resolveFormat(LyricsOrigin.SPL))
        assertEquals(LyricsExportFormat.ENHANCED_LRC_ANGLE, ExportFormatOption.IN_PLACE.resolveFormat(LyricsOrigin.LRC))
        assertEquals(LyricsExportFormat.EMBEDDED_SPL, ExportFormatOption.IN_PLACE.resolveFormat(LyricsOrigin.EMBEDDED))
        assertEquals(LyricsExportFormat.EMBEDDED_LRC, ExportFormatOption.EMBEDDED_LRC.resolveFormat(LyricsOrigin.SPL))
        assertEquals(LyricsExportFormat.EMBEDDED_TTML, ExportFormatOption.fromPrefValue("EMBEDDED_TTML").resolveFormat(LyricsOrigin.LRC))
    }

    @Test
    fun `places trailing whitespace inside pause gaps in SPL and TTML without breaking legato spacing`() {
        val gapDoc = AlignedLyricsDocument(
            lines = listOf(
                AlignedLyricsLine(
                    startMs = 36_308L,
                    endMs = 38_559L,
                    cells = listOf(
                        WordCell(36_308L, 37_260L, "线 "),
                        WordCell(38_009L, 38_559L, "那")
                    )
                ),
                AlignedLyricsLine(
                    startMs = 40_000L,
                    endMs = 41_000L,
                    cells = listOf(
                        WordCell(40_000L, 40_500L, "Hello "),
                        WordCell(40_500L, 41_000L, "world")
                    )
                )
            )
        )

        val spl = LyricsFormatters.toSpl(gapDoc)
        assertTrue(spl.contains("[00:36.308]线<00:37.260> <00:38.009>那<00:38.559>"), spl)
        assertTrue(spl.contains("[00:40.000]Hello <00:40.500>world<00:41.000>"), spl)

        val ttml = LyricsFormatters.toTtml(gapDoc)
        assertTrue(
            ttml.contains("""<span begin="00:36.308" end="00:37.260">线</span> <span begin="00:38.009" end="00:38.559">那</span>"""),
            ttml
        )
        assertTrue(
            ttml.contains("""<span begin="00:40.000" end="00:40.500">Hello </span><span begin="00:40.500" end="00:41.000">world</span>"""),
            ttml
        )
    }
}

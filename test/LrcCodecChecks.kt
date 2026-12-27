package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.codec.LrcCodec
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsSource

internal object LrcCodecChecks {
    fun run() {
        wholeSongOffsetPlacement()
        positiveAndNegativeOffsetBoundaries()
        inlineWordTimingBoundaries()
        multiTimestampBoundaries()
    }

    private fun wholeSongOffsetPlacement() {
        val header = LrcCodec.parse(
            """
            [offset:500]
            [00:01.00]第一句
            [00:03.00]第二句
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        val middle = LrcCodec.parse(
            """
            [00:01.00]第一句
            [offset:500]
            [00:03.00]第二句
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        val trailing = LrcCodec.parse(
            """
            [00:01.00]第一句
            [00:03.00]第二句
            [offset:+500]
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        for (doc in listOf(header, middle, trailing)) {
            check(doc.lines.size == 2)
            check(doc.lines[0].startMs == 1_500L && doc.lines[0].endMs == 3_500L) {
                "Expected [1500..3500], got ${doc.lines[0]}"
            }
            check(doc.lines[1].startMs == 3_500L && doc.lines[1].endMs == null) {
                "Expected [3500..null], got ${doc.lines[1]}"
            }
        }

        // Last valid offset wins; invalid trailing offset does not clobber a valid one.
        val lastWins = LrcCodec.parse(
            """
            [offset:500]
            [00:02.00]Line
            [offset:-300]
            [offset:invalid]
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        check(lastWins.lines.single().startMs == 1_700L)
    }

    private fun positiveAndNegativeOffsetBoundaries() {
        // Negative offset clamps at 0 while preserving chronological order of lines that clamp together.
        val clamped = LrcCodec.parse(
            """
            [00:03.00]Second
            [00:01.00]First
            [00:06.00]Third
            Plain untimed line
            [offset:-4000]
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        check(clamped.lines.map { it.text } == listOf("First", "Second", "Third", "Plain untimed line"))
        check(clamped.lines[0].startMs == 0L && clamped.lines[0].endMs == 0L)
        check(clamped.lines[1].startMs == 0L && clamped.lines[1].endMs == 2_000L)
        check(clamped.lines[2].startMs == 2_000L && clamped.lines[2].endMs == null)
        check(clamped.lines[3].startMs == null && clamped.lines[3].endMs == null)

        // Extreme Long offsets must saturate without overflow.
        val maxOffset = LrcCodec.parse("[00:01.00]Hi\n[offset:${Long.MAX_VALUE}]", LyricsSource.LOCAL)
        check(maxOffset.lines.single().startMs == Long.MAX_VALUE)
        val minOffset = LrcCodec.parse("[00:01.00]Hi\n[offset:${Long.MIN_VALUE}]", LyricsSource.LOCAL)
        check(minOffset.lines.single().startMs == 0L)
    }

    private fun inlineWordTimingBoundaries() {
        // Trailing [offset:] applies to inline words and preserves trailing inline end marker.
        val positive = LrcCodec.parse(
            """
            [00:01.00]<00:01.00>Hel<00:01.50>lo<00:02.20>
            [00:03.00]Wo<00:03.40>rld
            [offset:500]
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        check(positive.lines[0].startMs == 1_500L && positive.lines[0].endMs == 2_700L)
        check(positive.lines[0].words == listOf(LyricWord(1_500L, 2_000L, "Hel"), LyricWord(2_000L, 2_700L, "lo")))
        check(positive.lines[1].startMs == 3_500L && positive.lines[1].endMs == 4_200L)
        check(positive.lines[1].words == listOf(LyricWord(3_500L, 3_900L, "Wo"), LyricWord(3_900L, 4_200L, "rld")))

        // Negative offset clamps word startMs/endMs at 0 without ever producing negative endMs or endMs < startMs.
        val partialClamp = LrcCodec.parse(
            """
            [00:00.50]<00:00.50>Hello <00:01.20>world
            [offset:-1000]
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        val partialLine = partialClamp.lines.single()
        check(partialLine.startMs == 0L && partialLine.endMs == 500L)
        check(partialLine.words == listOf(LyricWord(0L, 200L, "Hello "), LyricWord(200L, 500L, "world")))

        val fullClamp = LrcCodec.parse(
            """
            [00:00.50]<00:00.50>Hello <00:01.00>world
            [offset:-5000]
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        val fullLine = fullClamp.lines.single()
        check(fullLine.startMs == 0L && fullLine.endMs == 0L)
        check(fullLine.words == listOf(LyricWord(0L, 0L, "Hello "), LyricWord(0L, 0L, "world")))
    }

    private fun multiTimestampBoundaries() {
        // Repeated plain timestamps with trailing negative offset.
        val plainMulti = LrcCodec.parse(
            """
            [00:01.00][00:10.00]Chorus
            [00:15.00]Outro
            [offset:-2000]
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        check(plainMulti.lines.size == 3)
        check(plainMulti.lines[0].startMs == 0L && plainMulti.lines[0].endMs == 8_000L && plainMulti.lines[0].text == "Chorus")
        check(plainMulti.lines[1].startMs == 8_000L && plainMulti.lines[1].endMs == 13_000L && plainMulti.lines[1].text == "Chorus")
        check(plainMulti.lines[2].startMs == 13_000L && plainMulti.lines[2].endMs == null)

        // Multi-timestamp enhanced LRC shifts inline word timings to each occurrence and applies whole-song offset.
        val enhancedMulti = LrcCodec.parse(
            """
            [00:10.00][00:01.00]<00:01.00>Cho<00:01.50>rus<00:02.00>
            [offset:-1600]
            """.trimIndent(),
            LyricsSource.LOCAL,
        )
        check(enhancedMulti.lines.size == 2)
        val first = enhancedMulti.lines[0]
        check(first.startMs == 0L && first.endMs == 400L) { "Expected first [0..400], got $first" }
        check(first.words == listOf(LyricWord(0L, 0L, "Cho"), LyricWord(0L, 400L, "rus"))) {
            "Unexpected first words: ${first.words}"
        }
        val second = enhancedMulti.lines[1]
        check(second.startMs == 8_400L && second.endMs == 9_400L) { "Expected second [8400..9400], got $second" }
        check(second.words == listOf(LyricWord(8_400L, 8_900L, "Cho"), LyricWord(8_900L, 9_400L, "rus"))) {
            "Unexpected second words: ${second.words}"
        }
    }
}

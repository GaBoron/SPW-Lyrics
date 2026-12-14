package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AcousticMatch
import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.SongCandidate
import dev.gaboron.spwlyrics.application.generation.SongTimeMap
import dev.gaboron.spwlyrics.application.generation.solveSongPath
import dev.gaboron.spwlyrics.domain.LyricWord

internal object GenerationPathChecks {
    fun run() {
        robustMap()
        globalChoice()
        projection()
        infeasibleRows()
    }

    private fun hit(start: Long, end: Long, score: Double = .9, reliability: Double = score, text: String = "歌") =
        SongCandidate(AcousticMatch(listOf(LyricWord(start, end, text)), emptyList(), score * 100), score, reliability)

    private fun solve(lines: List<AlignmentTarget>, rows: List<List<SongCandidate>>) =
        solveSongPath(lines, rows, 30_000, SongTimeMap.fit(lines, rows, 30_000))

    private fun robustMap() {
        val lines = List(10) { i -> AlignmentTarget("歌", 1_000L * i, 1_000L * i + 500) }
        val rows = lines.mapIndexed { i, line ->
            val start = line.startMs + 300 + i * 40
            when (i) {
                1, 3 -> emptyList()
                4 -> listOf(hit(start + 3_000, start + 3_500)) // Confident but isolated gross error
                6 -> listOf(hit(start, start + 500), hit(start + 600, start + 900, .92))
                else -> listOf(hit(start, start + 500))
            }
        }
        val map = SongTimeMap.fit(lines, rows, 30_000)
        check(map.map(1_000) == 1_340L && map.map(4_000) == 4_460L && map.map(6_500) == 7_060L)
        check(map.map(40_000) == 30_000L)
        val sparse = SongTimeMap.fit(lines.take(2), rows.take(2), 30_000, -50)
        check(sparse.map(1_000) == 950L && sparse.map(0) == 0L)
    }

    private fun globalChoice() {
        val lines = listOf(
            AlignmentTarget("歌", 0, 800), AlignmentTarget("歌", 300, 1400, voice = "other"),
            AlignmentTarget("歌", 900, 1200), AlignmentTarget("歌", 1300, 1800),
        )
        val rows = listOf(
            listOf(hit(0, 1500, .99), hit(0, 800, .80)), listOf(hit(300, 1400)),
            emptyList(), listOf(hit(1300, 1800)),
        )
        val result = solve(lines, rows)
        // The weaker, earlier finish wins. The unresolved line must not reset the occupied interval.
        check(result[0].single().endMs == 800L && result[1].single().startMs == 300L)
        check(result[2].isEmpty() && result[3].single().startMs == 1300L)
        val firstOnly = solve(lines.take(1), listOf(listOf(hit(0, 700, .6), hit(1900, 2500, .97))))
        check(firstOnly.single().single().startMs == 1900L)
    }

    private fun projection() {
        val lines = listOf(AlignmentTarget("歌", 100, 600), AlignmentTarget("歌", 600, 1100))
        val (a, b) = solve(lines, listOf(listOf(hit(100, 610, .95)), listOf(hit(580, 1100, .9, .3))))
        check(a.single().endMs == b.single().startMs && a.single().startMs in 90..99)
        check(a.single().endMs - a.single().startMs == 510L && b.single().endMs - b.single().startMs == 520L)
        val locked = lines[0].copy(lowerBoundMs = 100)
        val clipped = solve(listOf(locked), listOf(listOf(hit(95, 600)))).single().single()
        check(clipped.startMs == 100L && clipped.endMs == 605L)
    }

    private fun infeasibleRows() {
        val line = AlignmentTarget("歌", 100, 200, 100, 200)
        val rows = listOf(hit(90, 210), hit(170, 160), hit(100, 200, text = "错"), hit(100, 200, .1))
        check(solve(listOf(line), listOf(rows)).single().isEmpty())
        check(solve(listOf(line.copy(upperBoundMs = 100)), listOf(rows)).single().isEmpty())
        check(runCatching { solve(listOf(line.copy(upperBoundMs = 90)), listOf(rows)) }.isFailure)
    }
}

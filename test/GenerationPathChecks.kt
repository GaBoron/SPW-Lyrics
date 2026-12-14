package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AcousticMatch
import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.application.generation.GenerationSignal
import dev.gaboron.spwlyrics.application.generation.SongCandidate
import dev.gaboron.spwlyrics.application.generation.SongTimeMap
import dev.gaboron.spwlyrics.application.generation.solveSongPath
import dev.gaboron.spwlyrics.domain.LyricWord

internal object GenerationPathChecks {
    fun run() {
        linePriors()
        credibleAnchors()
        nonlinearClock()
        neighbouringPhrases()
        boundedProjection()
        robustMap()
        globalChoice()
        projection()
        infeasibleRows()
    }

    private fun hit(start: Long, end: Long, score: Double = .9, reliability: Double = score, text: String = "歌") =
        SongCandidate(AcousticMatch(listOf(LyricWord(start, end, text)), emptyList(), score * 100), score, reliability)

    private fun solve(lines: List<AlignmentTarget>, rows: List<List<SongCandidate>>) =
        solveSongPath(lines, rows, 30_000, SongTimeMap.fit(lines, rows, 30_000))

    private fun linePriors() {
        // D01: start matters for a near tie, not enough to override strong evidence.
        val line = AlignmentTarget("歌", 500, 2600)
        val starts = listOf(listOf(hit(1450, 2530, .92), hit(500, 2530, .90)))
        check(solve(listOf(line), starts).single().single().startMs == 500L)
        val flat = SongTimeMap.fit(listOf(line), starts, 30_000, 300, useTimePriors = false)
        check(flat.map(500) == 500L)
        check(solveSongPath(listOf(line), starts, 30_000, flat).single().single().startMs == 1450L)

        // D02: an actual release distinguishes these two paths; a fallback duration does not.
        val ends = listOf(listOf(hit(500, 1100, .91), hit(500, 2500, .90)))
        check(solve(listOf(line), ends).single().single().endMs == 2500L)
        check(solve(listOf(line.copy(explicitEnd = false)), ends).single().single().endMs == 1100L)
    }

    private fun credibleAnchors() {
        val lines = List(4) { i -> AlignmentTarget("歌", 1000L * i, 1000L * i + 400) }
        val rows = lines.mapIndexed { i, line ->
            val start = line.startMs + listOf(220, 260, 240, 3000)[i]
            listOf(hit(start, start + 400))
        }
        // D03/F07: rejecting the 3000 ms residual before refitting matters even to the
        // global estimate. Leaving it in the even-sized sample would yield +250 ms.
        check(SongTimeMap.fit(lines, rows, 30_000).map(1000) == 1240L)
        val small = lines.take(3)
        fun at(disputed: SongCandidate) =
            SongTimeMap.fit(small, rows.take(2) + listOf(listOf(disputed)), 30_000, 50).map(1000)
        // D08: overlapping decode windows are not independent votes. Disagreement,
        // insufficient reliability or simultaneous contradictory singers cannot teach the map.
        val candidate = rows[2].single()
        check(at(candidate.copy(windowAgreement = .9)) == 1240L)
        check(at(candidate.copy(windowAgreement = .1)) == 1050L)
        check(at(candidate.copy(windowAgreement = .5)) == 1050L) // Only self-support in two windows
        check(at(candidate.copy(reliability = .35)) == 1050L)
        val duet = small + small.last().copy(voice = "duet")
        val ambiguous = rows.take(3) + listOf(listOf(hit(3100, 3400)))
        check(SongTimeMap.fit(duet, ambiguous, 30_000, 50).map(1000) == 1050L)
    }

    private fun nonlinearClock() {
        // S04 / D04, D05, D07: a flat verse and a drifting chorus. The missing
        // observations must borrow from both earlier and later reliable neighbours.
        val lines = List(21) { i -> AlignmentTarget("歌", 1000L * i, 1000L * i + 400) }
        val rows = lines.mapIndexed { i, line ->
            val start = line.startMs + 200 + (i - 10).coerceAtLeast(0) * 60
            if (i == 3 || i == 16) emptyList() else listOf(hit(start, start + 400))
        }
        val map = SongTimeMap.fit(lines, rows, 30_000)
        check(map.map(3_000) == 3_200L && map.map(16_000) == 16_560L)
        check(map.map(6_000) - map.map(3_000) == 3_000L)
        check(map.map(19_000) - map.map(16_000) == 3_180L)
        val reverse = SongTimeMap.fit(lines.reversed(), rows.reversed(), 30_000)
        for (ms in 0L..23_000L step 20) {
            check(map.map(ms) == reverse.map(ms))
            check(map.map(ms + 20) >= map.map(ms))
        }
    }

    private fun neighbouringPhrases() {
        // S05 / D06: only the transition distinguishes consistent and inconsistent shifts.
        val lines = listOf(AlignmentTarget("歌", 100, 300), AlignmentTarget("歌", 1200, 1700))
        val rows = listOf(listOf(hit(400, 600)), listOf(hit(900, 1700, .91), hit(1500, 1700, .90)))
        check(solve(lines, rows).last().single().startMs == 1500L)

        // D09: the same inferred endpoint with and without a real pause in the selected PCM.
        val inferred = listOf(AlignmentTarget("歌", 0, 1000, explicitEnd = false), AlignmentTarget("歌", 1000, 1500))
        val options = listOf(listOf(hit(0, 1000, .906), hit(0, 700, .90)), listOf(hit(1000, 1500)))
        val timing = SongTimeMap.fit(inferred, options, 2000)
        fun release(pause: Boolean): Long {
            val samples = FloatArray(32_000) { i ->
                if (pause && i / 16 in 700 until 1000) 0f else (0.25 * kotlin.math.sin(i * .08)).toFloat()
            }
            val signal = GenerationSignal.analyze(samples, isolated = true)
            return solveSongPath(inferred, options, 2000, timing, signal = signal).first().single().endMs
        }
        check(release(true) == 700L && release(false) == 1000L)
    }

    private fun boundedProjection() {
        // S10: two neighbouring overlaps interact. All three phrases have to move,
        // but the anchor and every intra-phrase duration and silence must survive.
        val lines = listOf(AlignmentTarget("歌词", 100, 410, lowerBoundMs = 95),
            AlignmentTarget("歌", 390, 690), AlignmentTarget("歌", 680, 980))
        val words = listOf(LyricWord(100, 220, "歌"), LyricWord(270, 410, "词"))
        val first = SongCandidate(AcousticMatch(words, emptyList(), 90.0), .90, .90)
        val (a, b, c) = solve(lines, listOf(listOf(first), listOf(hit(390, 690)), listOf(hit(680, 980))))
        check(a == listOf(LyricWord(95, 215, "歌"), LyricWord(265, 405, "词")))
        check(b.single() == LyricWord(405, 705, "歌") && c.single() == LyricWord(705, 1005, "歌"))
    }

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

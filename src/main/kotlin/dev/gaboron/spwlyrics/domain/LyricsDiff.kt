package dev.gaboron.spwlyrics.domain

import kotlin.math.abs

enum class TextDiffOp { EQUAL, REMOVED, ADDED }

data class TextDiffSpan(
    val op: TextDiffOp,
    val text: String,
)

enum class WordTimingDiffKind { NONE, ADDED, REMOVED, UNIFORM_SHIFT, CHANGED }

enum class WordChangeOp { ADDED, REMOVED, TIMING, TEXT_AND_TIMING }

data class WordTimingChange(
    val op: WordChangeOp,
    val oldWord: String?,
    val newWord: String?,
    val oldStartMs: Long?,
    val oldEndMs: Long?,
    val newStartMs: Long?,
    val newEndMs: Long?,
) {
    val word: String get() = newWord ?: oldWord.orEmpty()
    val startDeltaMs: Long? get() = if (oldStartMs != null && newStartMs != null) newStartMs - oldStartMs else null
    val endDeltaMs: Long? get() = if (oldEndMs != null && newEndMs != null) newEndMs - oldEndMs else null
}

data class WordTimingDiff(
    val kind: WordTimingDiffKind,
    val uniformDeltaMs: Long? = null,
    val oldWordCount: Int = 0,
    val newWordCount: Int = 0,
    val changes: List<WordTimingChange> = emptyList(),
)

data class NormalizedLyricLine(
    val originalIndex: Int,
    val startMs: Long?,
    val endMs: Long?,
    val text: String,
    val translation: String?,
    val romanization: String?,
    val duet: Boolean,
    val background: Boolean,
    val words: List<LyricWord>,
) {
    /** Semantic equality ignores raw source format, agent IDs, and implicit vs explicit line ends. */
    fun sameSemantics(other: NormalizedLyricLine): Boolean =
        startMs == other.startMs &&
            endMs == other.endMs &&
            text == other.text &&
            translation == other.translation &&
            romanization == other.romanization &&
            duet == other.duet &&
            background == other.background &&
            words == other.words
}

enum class LyricDiffKind { EQUAL, ADDED, REMOVED, MODIFIED }

data class LyricFieldDiff(
    val oldValue: String?,
    val newValue: String?,
    val spans: List<TextDiffSpan>,
) {
    val changed: Boolean get() = oldValue != newValue
}

data class LyricLineDiff(
    val kind: LyricDiffKind,
    val oldIndex: Int?,
    val newIndex: Int?,
    val oldLine: NormalizedLyricLine?,
    val newLine: NormalizedLyricLine?,
    val textSpans: List<TextDiffSpan> = emptyList(),
    val translationDiff: LyricFieldDiff? = null,
    val romanizationDiff: LyricFieldDiff? = null,
    val startChanged: Boolean = false,
    val endChanged: Boolean = false,
    val voiceChanged: Boolean = false,
    val backgroundChanged: Boolean = false,
    val wordTimingDiff: WordTimingDiff = WordTimingDiff(WordTimingDiffKind.NONE),
) {
    val textChanged: Boolean
        get() = kind == LyricDiffKind.MODIFIED && oldLine?.text != newLine?.text
}

data class LyricsDiffSummary(
    val addedCount: Int,
    val removedCount: Int,
    val modifiedCount: Int,
    val unchangedCount: Int,
    val textChangedCount: Int,
    val translationChangedCount: Int,
    val romanizationChangedCount: Int,
    val timingChangedCount: Int,
    val voiceChangedCount: Int,
    val wordTimingChangedCount: Int,
) {
    val hasChanges: Boolean get() = addedCount > 0 || removedCount > 0 || modifiedCount > 0
}

data class LyricsDiffHunk(
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    val entries: List<LyricLineDiff>,
)

sealed interface LyricsDiffSection {
    data class Hunk(val hunk: LyricsDiffHunk) : LyricsDiffSection
    data class Gap(val id: Int, val entries: List<LyricLineDiff>) : LyricsDiffSection
}

data class LyricsDiffResult(
    val entries: List<LyricLineDiff>,
    val sections: List<LyricsDiffSection>,
    val summary: LyricsDiffSummary,
) {
    val hasChanges: Boolean get() = summary.hasChanges
}

/**
 * Computes a semantic, git-diff-style comparison between two parsed lyrics documents.
 *
 * Raw format syntax (TTML tags, LRC/SPL timestamps, whitespace, and agent identifiers)
 * is never compared directly; lines are normalized before alignment and paired into
 * structured modifications with inline text, secondary-line, timing, voice, and word-timing diffs.
 */
object LyricsDiff {
    private const val MIN_PAIR_SIMILARITY = 0.45
    private const val MAX_DP_CELLS = 250_000
    private const val MAX_TEXT_DP_CELLS = 64_000
    private const val MAX_WORD_CHANGES = 12
    const val DEFAULT_CONTEXT_LINES = 3

    fun compare(
        oldDocument: LyricsDocument?,
        newDocument: LyricsDocument?,
        oldMainAgent: String = "v1",
        newMainAgent: String = "v1",
        contextLines: Int = DEFAULT_CONTEXT_LINES,
    ): LyricsDiffResult = compareLines(
        oldLines = oldDocument?.lines.orEmpty(),
        newLines = newDocument?.lines.orEmpty(),
        oldMainAgent = oldMainAgent,
        newMainAgent = newMainAgent,
        contextLines = contextLines,
    )

    fun compareLines(
        oldLines: List<LyricLine>,
        newLines: List<LyricLine>,
        oldMainAgent: String = "v1",
        newMainAgent: String = "v1",
        contextLines: Int = DEFAULT_CONTEXT_LINES,
    ): LyricsDiffResult {
        val left = normalize(oldLines, oldMainAgent)
        val right = normalize(newLines, newMainAgent)
        val rawOps = alignExact(left, right)
        val entries = pairHunks(rawOps)
        val summary = summarize(entries)
        val sections = buildSections(entries, contextLines.coerceAtLeast(0))
        return LyricsDiffResult(entries, sections, summary)
    }

    private fun normalize(lines: List<LyricLine>, mainAgent: String): List<NormalizedLyricLine> =
        lines.asSequence()
            .filterNot(LyricLine::sourceCredit)
            .mapIndexed { index, line ->
                NormalizedLyricLine(
                    originalIndex = index + 1,
                    startMs = line.startMs,
                    endMs = line.effectiveEndMs(),
                    text = line.text,
                    translation = line.translation?.takeIf(String::isNotBlank),
                    romanization = line.romanization?.takeIf(String::isNotBlank),
                    duet = !line.agent.isNullOrBlank() && line.agent != mainAgent,
                    background = line.background,
                    words = line.words,
                )
            }
            .toList()

    private sealed interface RawOp {
        data class Equal(val left: NormalizedLyricLine, val right: NormalizedLyricLine) : RawOp
        data class Remove(val left: NormalizedLyricLine) : RawOp
        data class Add(val right: NormalizedLyricLine) : RawOp
    }

    private fun alignExact(left: List<NormalizedLyricLine>, right: List<NormalizedLyricLine>): List<RawOp> {
        var prefix = 0
        while (prefix < left.size && prefix < right.size && left[prefix].sameSemantics(right[prefix])) {
            prefix++
        }
        var suffix = 0
        while (
            suffix < left.size - prefix &&
            suffix < right.size - prefix &&
            left[left.lastIndex - suffix].sameSemantics(right[right.lastIndex - suffix])
        ) {
            suffix++
        }
        val midLeft = left.subList(prefix, left.size - suffix)
        val midRight = right.subList(prefix, right.size - suffix)
        return buildList(left.size + right.size) {
            for (i in 0 until prefix) add(RawOp.Equal(left[i], right[i]))
            if (midLeft.isEmpty()) {
                midRight.forEach { add(RawOp.Add(it)) }
            } else if (midRight.isEmpty()) {
                midLeft.forEach { add(RawOp.Remove(it)) }
            } else if (midLeft.size.toLong() * midRight.size.toLong() <= MAX_DP_CELLS) {
                addAll(lcsAlign(midLeft, midRight))
            } else {
                addAll(anchorAlign(midLeft, midRight))
            }
            for (i in 0 until suffix) {
                val li = left.size - suffix + i
                val ri = right.size - suffix + i
                add(RawOp.Equal(left[li], right[ri]))
            }
        }
    }

    private fun lcsAlign(left: List<NormalizedLyricLine>, right: List<NormalizedLyricLine>): List<RawOp> {
        val n = left.size
        val m = right.size
        val cols = m + 1
        val dp = IntArray((n + 1) * cols)
        for (i in n - 1 downTo 0) {
            val row = i * cols
            val nextRow = (i + 1) * cols
            for (j in m - 1 downTo 0) {
                dp[row + j] = if (left[i].sameSemantics(right[j])) {
                    dp[nextRow + j + 1] + 1
                } else {
                    maxOf(dp[nextRow + j], dp[row + j + 1])
                }
            }
        }
        return buildList(n + m) {
            var i = 0
            var j = 0
            while (i < n && j < m) {
                if (left[i].sameSemantics(right[j])) {
                    add(RawOp.Equal(left[i], right[j]))
                    i++
                    j++
                } else if (dp[(i + 1) * cols + j] >= dp[i * cols + j + 1]) {
                    add(RawOp.Remove(left[i]))
                    i++
                } else {
                    add(RawOp.Add(right[j]))
                    j++
                }
            }
            while (i < n) add(RawOp.Remove(left[i++]))
            while (j < m) add(RawOp.Add(right[j++]))
        }
    }

    /** Fallback for very large lyric files: anchor identical lines monotonically without an O(N*M) table. */
    private fun anchorAlign(left: List<NormalizedLyricLine>, right: List<NormalizedLyricLine>): List<RawOp> {
        val rightByText = right.withIndex().groupBy({ it.value.text }, { it.index })
        val result = ArrayList<RawOp>(left.size + right.size)
        var rightCursor = 0
        for (line in left) {
            val candidates = rightByText[line.text]
            val matchIndex = candidates?.firstOrNull { it >= rightCursor && right[it].sameSemantics(line) }
            if (matchIndex != null) {
                while (rightCursor < matchIndex) result.add(RawOp.Add(right[rightCursor++]))
                result.add(RawOp.Equal(line, right[matchIndex]))
                rightCursor = matchIndex + 1
            } else {
                result.add(RawOp.Remove(line))
            }
        }
        while (rightCursor < right.size) result.add(RawOp.Add(right[rightCursor++]))
        return result
    }

    private fun pairHunks(ops: List<RawOp>): List<LyricLineDiff> {
        val result = ArrayList<LyricLineDiff>(ops.size)
        var index = 0
        while (index < ops.size) {
            val op = ops[index]
            if (op is RawOp.Equal) {
                result.add(
                    LyricLineDiff(
                        kind = LyricDiffKind.EQUAL,
                        oldIndex = op.left.originalIndex,
                        newIndex = op.right.originalIndex,
                        oldLine = op.left,
                        newLine = op.right,
                    ),
                )
                index++
                continue
            }
            val removed = ArrayList<NormalizedLyricLine>()
            val added = ArrayList<NormalizedLyricLine>()
            while (index < ops.size && ops[index] !is RawOp.Equal) {
                when (val current = ops[index]) {
                    is RawOp.Remove -> removed.add(current.left)
                    is RawOp.Add -> added.add(current.right)
                    is RawOp.Equal -> Unit
                }
                index++
            }
            result.addAll(pairChangedBlock(removed, added))
        }
        return result
    }

    private fun pairChangedBlock(
        removed: List<NormalizedLyricLine>,
        added: List<NormalizedLyricLine>,
    ): List<LyricLineDiff> {
        if (removed.isEmpty()) return added.map(::addedDiff)
        if (added.isEmpty()) return removed.map(::removedDiff)
        val n = removed.size
        val m = added.size
        if (n.toLong() * m.toLong() > MAX_DP_CELLS) {
            return greedyPairBlock(removed, added)
        }
        val cols = m + 1
        val scores = DoubleArray((n + 1) * cols)
        val choices = ByteArray((n + 1) * cols)
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                val cell = i * cols + j
                val skipLeft = scores[(i + 1) * cols + j]
                val skipRight = scores[i * cols + j + 1]
                var best = skipLeft
                var choice: Byte = 1
                if (skipRight > best) {
                    best = skipRight
                    choice = 2
                }
                val sim = pairSimilarity(removed[i], added[j])
                if (sim >= MIN_PAIR_SIMILARITY) {
                    val pair = sim + scores[(i + 1) * cols + j + 1]
                    if (pair > best) {
                        best = pair
                        choice = 3
                    }
                }
                scores[cell] = best
                choices[cell] = choice
            }
        }
        return buildList(n + m) {
            var i = 0
            var j = 0
            while (i < n && j < m) {
                when (choices[i * cols + j].toInt()) {
                    3 -> {
                        add(modifiedDiff(removed[i], added[j]))
                        i++
                        j++
                    }
                    1 -> add(removedDiff(removed[i++]))
                    else -> add(addedDiff(added[j++]))
                }
            }
            while (i < n) add(removedDiff(removed[i++]))
            while (j < m) add(addedDiff(added[j++]))
        }
    }

    private fun greedyPairBlock(
        removed: List<NormalizedLyricLine>,
        added: List<NormalizedLyricLine>,
    ): List<LyricLineDiff> {
        val result = ArrayList<LyricLineDiff>(removed.size + added.size)
        var j = 0
        for (oldLine in removed) {
            val match = (j until minOf(added.size, j + 8)).firstOrNull { pairSimilarity(oldLine, added[it]) >= MIN_PAIR_SIMILARITY }
            if (match != null) {
                while (j < match) result.add(addedDiff(added[j++]))
                result.add(modifiedDiff(oldLine, added[match]))
                j = match + 1
            } else {
                result.add(removedDiff(oldLine))
            }
        }
        while (j < added.size) result.add(addedDiff(added[j++]))
        return result
    }

    /** Scores whether a removed and added line represent an edited version of the same lyric line. */
    private fun pairSimilarity(left: NormalizedLyricLine, right: NormalizedLyricLine): Double {
        if (left.text == right.text) {
            var score = 1.0
            if (left.startMs != null && right.startMs != null) {
                val delta = abs(left.startMs - right.startMs)
                score += (1.0 - (delta / 10_000.0).coerceAtMost(1.0)) * 0.5
            }
            if (left.background == right.background) score += 0.15
            if (left.duet == right.duet) score += 0.1
            return score
        }
        val textSim = textSimilarity(left.text, right.text)
        if (textSim >= MIN_PAIR_SIMILARITY) return textSim
        val sameTime = left.startMs != null && right.startMs != null && abs(left.startMs - right.startMs) <= 250L
        return if (sameTime && textSim >= 0.2) 0.5 + textSim * 0.2 else textSim
    }

    private fun textSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val left = a.lowercase()
        val right = b.lowercase()
        if (left.length == 1 || right.length == 1) {
            return if (left.contains(right) || right.contains(left)) 0.5 else 0.0
        }
        val leftCounts = bigrams(left)
        val rightCounts = bigrams(right)
        var overlap = 0
        for ((gram, count) in leftCounts) {
            overlap += minOf(count, rightCounts[gram] ?: 0)
        }
        val total = (left.length - 1) + (right.length - 1)
        return if (total <= 0) 0.0 else (2.0 * overlap) / total
    }

    private fun bigrams(value: String): Map<String, Int> {
        val counts = HashMap<String, Int>(value.length)
        for (i in 0 until value.length - 1) {
            val gram = value.substring(i, i + 2)
            counts[gram] = (counts[gram] ?: 0) + 1
        }
        return counts
    }

    private fun addedDiff(line: NormalizedLyricLine) = LyricLineDiff(
        kind = LyricDiffKind.ADDED,
        oldIndex = null,
        newIndex = line.originalIndex,
        oldLine = null,
        newLine = line,
    )

    private fun removedDiff(line: NormalizedLyricLine) = LyricLineDiff(
        kind = LyricDiffKind.REMOVED,
        oldIndex = line.originalIndex,
        newIndex = null,
        oldLine = line,
        newLine = null,
    )

    private fun modifiedDiff(oldLine: NormalizedLyricLine, newLine: NormalizedLyricLine): LyricLineDiff {
        val textSpans = if (oldLine.text == newLine.text) {
            listOf(TextDiffSpan(TextDiffOp.EQUAL, newLine.text))
        } else {
            diffText(oldLine.text, newLine.text)
        }
        val translationDiff = fieldDiff(oldLine.translation, newLine.translation)
        val romanizationDiff = fieldDiff(oldLine.romanization, newLine.romanization)
        return LyricLineDiff(
            kind = LyricDiffKind.MODIFIED,
            oldIndex = oldLine.originalIndex,
            newIndex = newLine.originalIndex,
            oldLine = oldLine,
            newLine = newLine,
            textSpans = textSpans,
            translationDiff = translationDiff,
            romanizationDiff = romanizationDiff,
            startChanged = oldLine.startMs != newLine.startMs,
            endChanged = oldLine.endMs != newLine.endMs,
            voiceChanged = oldLine.duet != newLine.duet,
            backgroundChanged = oldLine.background != newLine.background,
            wordTimingDiff = diffWords(oldLine.words, newLine.words),
        )
    }

    private fun fieldDiff(oldValue: String?, newValue: String?): LyricFieldDiff? {
        if (oldValue == newValue) return null
        val spans = when {
            oldValue == null -> listOf(TextDiffSpan(TextDiffOp.ADDED, newValue.orEmpty()))
            newValue == null -> listOf(TextDiffSpan(TextDiffOp.REMOVED, oldValue))
            else -> diffText(oldValue, newValue)
        }
        return LyricFieldDiff(oldValue, newValue, spans)
    }

    internal fun diffText(oldText: String, newText: String): List<TextDiffSpan> {
        if (oldText == newText) return if (oldText.isEmpty()) emptyList() else listOf(TextDiffSpan(TextDiffOp.EQUAL, oldText))
        val left = tokenize(oldText)
        val right = tokenize(newText)
        var prefix = 0
        while (prefix < left.size && prefix < right.size && left[prefix] == right[prefix]) prefix++
        var suffix = 0
        while (
            suffix < left.size - prefix &&
            suffix < right.size - prefix &&
            left[left.lastIndex - suffix] == right[right.lastIndex - suffix]
        ) {
            suffix++
        }
        val midLeft = left.subList(prefix, left.size - suffix)
        val midRight = right.subList(prefix, right.size - suffix)
        val spans = ArrayList<TextDiffSpan>(left.size + right.size)
        for (i in 0 until prefix) appendSpan(spans, TextDiffOp.EQUAL, left[i])
        if (midLeft.isEmpty()) {
            midRight.forEach { appendSpan(spans, TextDiffOp.ADDED, it) }
        } else if (midRight.isEmpty()) {
            midLeft.forEach { appendSpan(spans, TextDiffOp.REMOVED, it) }
        } else if (midLeft.size.toLong() * midRight.size.toLong() <= MAX_TEXT_DP_CELLS) {
            val n = midLeft.size
            val m = midRight.size
            val cols = m + 1
            val dp = IntArray((n + 1) * cols)
            for (i in n - 1 downTo 0) {
                for (j in m - 1 downTo 0) {
                    dp[i * cols + j] = if (midLeft[i] == midRight[j]) {
                        dp[(i + 1) * cols + j + 1] + 1
                    } else {
                        maxOf(dp[(i + 1) * cols + j], dp[i * cols + j + 1])
                    }
                }
            }
            var i = 0
            var j = 0
            while (i < n && j < m) {
                if (midLeft[i] == midRight[j]) {
                    appendSpan(spans, TextDiffOp.EQUAL, midLeft[i])
                    i++
                    j++
                } else if (dp[(i + 1) * cols + j] >= dp[i * cols + j + 1]) {
                    appendSpan(spans, TextDiffOp.REMOVED, midLeft[i++])
                } else {
                    appendSpan(spans, TextDiffOp.ADDED, midRight[j++])
                }
            }
            while (i < n) appendSpan(spans, TextDiffOp.REMOVED, midLeft[i++])
            while (j < m) appendSpan(spans, TextDiffOp.ADDED, midRight[j++])
        } else {
            appendSpan(spans, TextDiffOp.REMOVED, midLeft.joinToString(""))
            appendSpan(spans, TextDiffOp.ADDED, midRight.joinToString(""))
        }
        for (i in 0 until suffix) appendSpan(spans, TextDiffOp.EQUAL, left[left.size - suffix + i])
        return spans
    }

    /** Keeps ASCII/Latin words together while diffing CJK and punctuation per character. */
    private fun tokenize(value: String): List<String> {
        if (value.isEmpty()) return emptyList()
        val tokens = ArrayList<String>(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (isWordChar(ch)) {
                val start = i
                i++
                while (i < value.length && isWordChar(value[i])) i++
                tokens.add(value.substring(start, i))
            } else {
                tokens.add(value.substring(i, i + 1))
                i++
            }
        }
        return tokens
    }

    private fun isWordChar(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '\''

    private fun appendSpan(spans: MutableList<TextDiffSpan>, op: TextDiffOp, text: String) {
        if (text.isEmpty()) return
        val last = spans.lastOrNull()
        if (last != null && last.op == op) {
            spans[spans.lastIndex] = last.copy(text = last.text + text)
        } else {
            spans.add(TextDiffSpan(op, text))
        }
    }

    private fun diffWords(oldWords: List<LyricWord>, newWords: List<LyricWord>): WordTimingDiff {
        if (oldWords == newWords) return WordTimingDiff(WordTimingDiffKind.NONE, oldWordCount = oldWords.size, newWordCount = newWords.size)
        if (oldWords.isEmpty()) return WordTimingDiff(WordTimingDiffKind.ADDED, newWordCount = newWords.size)
        if (newWords.isEmpty()) return WordTimingDiff(WordTimingDiffKind.REMOVED, oldWordCount = oldWords.size)

        if (oldWords.size == newWords.size && oldWords.indices.all { oldWords[it].text == newWords[it].text }) {
            val startDelta = newWords.first().startMs - oldWords.first().startMs
            val uniform = startDelta != 0L && oldWords.indices.all { i ->
                newWords[i].startMs - oldWords[i].startMs == startDelta &&
                    newWords[i].endMs - oldWords[i].endMs == startDelta
            }
            if (uniform) {
                return WordTimingDiff(
                    kind = WordTimingDiffKind.UNIFORM_SHIFT,
                    uniformDeltaMs = startDelta,
                    oldWordCount = oldWords.size,
                    newWordCount = newWords.size,
                )
            }
        }

        val changes = alignWordChanges(oldWords, newWords)
        return WordTimingDiff(
            kind = WordTimingDiffKind.CHANGED,
            oldWordCount = oldWords.size,
            newWordCount = newWords.size,
            changes = changes,
        )
    }

    /** Aligns words by text so inserting or removing one word doesn't cascade every following word as changed. */
    private fun alignWordChanges(oldWords: List<LyricWord>, newWords: List<LyricWord>): List<WordTimingChange> {
        val n = oldWords.size
        val m = newWords.size
        if (n.toLong() * m.toLong() > MAX_TEXT_DP_CELLS) {
            return (0 until maxOf(n, m)).mapNotNull { i ->
                val oldWord = oldWords.getOrNull(i)
                val newWord = newWords.getOrNull(i)
                if (oldWord == newWord) null else buildWordChange(oldWord, newWord)
            }
        }
        val cols = m + 1
        val dp = IntArray((n + 1) * cols)
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i * cols + j] = if (oldWords[i].text == newWords[j].text) {
                    dp[(i + 1) * cols + j + 1] + 1
                } else {
                    maxOf(dp[(i + 1) * cols + j], dp[i * cols + j + 1])
                }
            }
        }
        val raw = ArrayList<Pair<LyricWord?, LyricWord?>>(n + m)
        var i = 0
        var j = 0
        while (i < n && j < m) {
            if (oldWords[i].text == newWords[j].text) {
                raw.add(oldWords[i] to newWords[j])
                i++
                j++
            } else if (dp[(i + 1) * cols + j] >= dp[i * cols + j + 1]) {
                raw.add(oldWords[i++] to null)
            } else {
                raw.add(null to newWords[j++])
            }
        }
        while (i < n) raw.add(oldWords[i++] to null)
        while (j < m) raw.add(null to newWords[j++])

        // Pair adjacent removed/added gaps in order as TEXT_AND_TIMING replacements.
        val changes = ArrayList<WordTimingChange>()
        var idx = 0
        while (idx < raw.size) {
            val (oldW, newW) = raw[idx]
            if (oldW != null && newW != null) {
                if (oldW != newW) changes.add(buildWordChange(oldW, newW))
                idx++
                continue
            }
            val removed = ArrayList<LyricWord>()
            val added = ArrayList<LyricWord>()
            while (idx < raw.size && (raw[idx].first == null || raw[idx].second == null)) {
                raw[idx].first?.let(removed::add)
                raw[idx].second?.let(added::add)
                idx++
            }
            val paired = minOf(removed.size, added.size)
            for (k in 0 until paired) changes.add(buildWordChange(removed[k], added[k]))
            for (k in paired until removed.size) changes.add(buildWordChange(removed[k], null))
            for (k in paired until added.size) changes.add(buildWordChange(null, added[k]))
        }
        return changes
    }

    private fun buildWordChange(oldWord: LyricWord?, newWord: LyricWord?): WordTimingChange {
        val op = when {
            oldWord == null -> WordChangeOp.ADDED
            newWord == null -> WordChangeOp.REMOVED
            oldWord.text == newWord.text -> WordChangeOp.TIMING
            else -> WordChangeOp.TEXT_AND_TIMING
        }
        return WordTimingChange(
            op = op,
            oldWord = oldWord?.text,
            newWord = newWord?.text,
            oldStartMs = oldWord?.startMs,
            oldEndMs = oldWord?.endMs,
            newStartMs = newWord?.startMs,
            newEndMs = newWord?.endMs,
        )
    }

    private fun summarize(entries: List<LyricLineDiff>): LyricsDiffSummary {
        var added = 0
        var removed = 0
        var modified = 0
        var unchanged = 0
        var textChanged = 0
        var translationChanged = 0
        var romanizationChanged = 0
        var timingChanged = 0
        var voiceChanged = 0
        var wordTimingChanged = 0
        for (entry in entries) {
            when (entry.kind) {
                LyricDiffKind.EQUAL -> unchanged++
                LyricDiffKind.ADDED -> added++
                LyricDiffKind.REMOVED -> removed++
                LyricDiffKind.MODIFIED -> {
                    modified++
                    if (entry.textChanged) textChanged++
                    if (entry.translationDiff != null) translationChanged++
                    if (entry.romanizationDiff != null) romanizationChanged++
                    if (entry.startChanged || entry.endChanged) timingChanged++
                    if (entry.voiceChanged || entry.backgroundChanged) voiceChanged++
                    if (entry.wordTimingDiff.kind != WordTimingDiffKind.NONE) wordTimingChanged++
                }
            }
        }
        return LyricsDiffSummary(
            addedCount = added,
            removedCount = removed,
            modifiedCount = modified,
            unchangedCount = unchanged,
            textChangedCount = textChanged,
            translationChangedCount = translationChanged,
            romanizationChangedCount = romanizationChanged,
            timingChangedCount = timingChanged,
            voiceChangedCount = voiceChanged,
            wordTimingChangedCount = wordTimingChanged,
        )
    }

    private fun buildSections(entries: List<LyricLineDiff>, contextLines: Int): List<LyricsDiffSection> {
        if (entries.isEmpty()) return emptyList()
        val changedIndices = entries.indices.filter { entries[it].kind != LyricDiffKind.EQUAL }
        if (changedIndices.isEmpty()) {
            return listOf(LyricsDiffSection.Gap(id = 0, entries = entries))
        }
        val sections = ArrayList<LyricsDiffSection>()
        var gapId = 0
        var cursor = 0
        var rangeStart = (changedIndices.first() - contextLines).coerceAtLeast(0)
        var rangeEnd = (changedIndices.first() + contextLines).coerceAtMost(entries.lastIndex)

        fun flushHunk(start: Int, end: Int) {
            if (cursor < start) {
                sections.add(LyricsDiffSection.Gap(gapId++, entries.subList(cursor, start)))
            }
            val slice = entries.subList(start, end + 1)
            val oldStart = slice.firstNotNullOfOrNull { it.oldIndex } ?: 0
            val oldCount = slice.count { it.oldIndex != null }
            val newStart = slice.firstNotNullOfOrNull { it.newIndex } ?: 0
            val newCount = slice.count { it.newIndex != null }
            sections.add(LyricsDiffSection.Hunk(LyricsDiffHunk(oldStart, oldCount, newStart, newCount, slice)))
            cursor = end + 1
        }

        for (i in 1 until changedIndices.size) {
            val nextStart = (changedIndices[i] - contextLines).coerceAtLeast(0)
            val nextEnd = (changedIndices[i] + contextLines).coerceAtMost(entries.lastIndex)
            if (nextStart <= rangeEnd + 1) {
                rangeEnd = maxOf(rangeEnd, nextEnd)
            } else {
                flushHunk(rangeStart, rangeEnd)
                rangeStart = nextStart
                rangeEnd = nextEnd
            }
        }
        flushHunk(rangeStart, rangeEnd)
        if (cursor < entries.size) {
            sections.add(LyricsDiffSection.Gap(gapId, entries.subList(cursor, entries.size)))
        }
        return sections
    }

    fun formatWordChangesPreview(diff: WordTimingDiff, maxItems: Int = MAX_WORD_CHANGES): List<WordTimingChange> =
        diff.changes.take(maxItems)
}

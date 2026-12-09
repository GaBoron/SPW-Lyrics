package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.EditableLyrics
import dev.gaboron.spwlyrics.domain.EditableLyricLine
import dev.gaboron.spwlyrics.domain.EditableLyricWord
import dev.gaboron.spwlyrics.domain.TimingSplit
import org.w3c.dom.Element
import org.w3c.dom.Node

internal data class TimingTextChange(val raw: String, val message: String)

/** Resegments lyric text while projecting existing times onto the new word boundaries. */
internal object TimingWordPreparation {
    private const val LATIN = "[\\p{IsLatin}&&\\p{L}]\\p{M}*+"
    private const val CJK_LETTER = "[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{IsBopomofo}]"
    private const val CJK = "$CJK_LETTER\\p{M}*+"
    private const val OTHER_LETTER = "(?!$CJK_LETTER)\\p{L}\\p{M}*+"
    private val whitespace = Regex("(?U)\\s+|\\S+")
    private val latinWord = Regex("(?:$LATIN)++(?:['’](?:$LATIN)++)*+")
    private val cjkCharacter = Regex(CJK)
    private val cjkRun = Regex("(?:$CJK)++")
    private val units = Regex("(?U)${latinWord.pattern}|(?:$CJK)++|(?:$OTHER_LETTER)++|\\d+|\\s+|\\X")
    private val punctuation = Regex("\\p{P}+")

    fun prepare(base: EditableLyrics, mode: TimingSplit, onlyUntimed: Boolean = false): TimingTextChange {
        var prepared = 0
        val songIsJapanese = mode == TimingSplit.PRONUNCIATION && TimingPronunciation.likelyJapanese(base.lines)
        val raw = TtmlEditCodec.apply(base, emptyMap()) { _, targets ->
            base.lines.filter { it.text.isNotBlank() && (!onlyUntimed || it.words.isEmpty()) }.forEach { line ->
                if (splitLine(targets.getValue(line.id), line, mode, TimingPronunciation.isJapanese(line, songIsJapanese))) prepared++
            }
        }
        return if (prepared == 0) TimingTextChange(base.raw, "歌词已符合所选分词方式，或含有需保留的标记。")
        else TimingTextChange(raw, "已重新分词 $prepared 行。")
    }

    private fun splitLine(element: Element, line: EditableLyricLine, mode: TimingSplit, japanese: Boolean): Boolean {
        val children = (0 until element.childNodes.length).map { element.childNodes.item(it) }
        val elements = children.filterIsInstance<Element>()
        val wordsByChild = line.words.groupBy {
            elements[it.path[line.path.size]]
        }
        val start = LyricEditTime.parse(line.start) ?: 0L
        val end = maxOf(LyricEditTime.parse(line.end) ?: start, start)
        val nextStarts = LongArray(children.size)
        var nextStart = end
        for (index in children.indices.reversed()) {
            wordsByChild[children[index]]?.firstOrNull()?.let { nextStart = LyricEditTime.parse(it.start) ?: nextStart }
            nextStarts[index] = nextStart
        }

        var batchStart = start
        var previousEnd = start
        var changed = false
        val batch = mutableListOf<Pair<Node, TimingTextPiece>>()
        for ((index, child) in children.withIndex()) {
            val words = wordsByChild[child].orEmpty()
            val word = words.singleOrNull()
            when {
                child.nodeType == Node.TEXT_NODE || child.nodeType == Node.CDATA_SECTION_NODE ->
                    batch += child to TimingTextPiece(child.nodeValue)
                child is Element && word != null && child.isSimpleTimingSpan(word) ->
                    batch += child to TimingTextPiece(word.text, word.timeRange())
                else -> {
                    if (replaceBatch(element, child, batch, mode, japanese, batchStart, nextStarts[index], line.words.isNotEmpty())) changed = true
                    batch.clear()
                }
            }
            words.lastOrNull()?.let { previousEnd = LyricEditTime.parse(it.end) ?: previousEnd }
            if (batch.isEmpty()) batchStart = previousEnd
        }
        return replaceBatch(element, null, batch, mode, japanese, batchStart, end, line.words.isNotEmpty()) || changed
    }

    private fun Element.isSimpleTimingSpan(word: EditableLyricWord): Boolean =
        localName == "span" && !word.hasMarkup && word.text == textContent &&
            (0 until attributes.length).all { attributes.item(it).nodeName in setOf("begin", "end", "dur") } &&
            (0 until childNodes.length).all { childNodes.item(it).nodeType in setOf(Node.TEXT_NODE, Node.CDATA_SECTION_NODE) }

    private fun EditableLyricWord.timeRange(): LongRange {
        val begin = checkNotNull(LyricEditTime.parse(start))
        return begin..maxOf(begin, checkNotNull(LyricEditTime.parse(end)))
    }

    private fun replaceBatch(element: Element, anchor: Node?, batch: List<Pair<Node, TimingTextPiece>>, mode: TimingSplit, japanese: Boolean,
        start: Long, end: Long, hasWordTimes: Boolean): Boolean {
        if (batch.isEmpty()) return false
        val before = batch.map { it.second }
        val text = before.joinToString("") { it.text }
        if (text.isBlank()) return false
        val parts = tokens(text, mode, japanese)
        check(parts.joinToString("") == text) { "分词结果与歌词正文不一致。" }
        val after = TimingWordRanges.project(before, parts, start, maxOf(start, end), hasWordTimes)
        if (after == before) return false
        val xml = element.ownerDocument
        batch.forEach { (node, _) -> element.removeChild(node) }
        after.forEach { (value, range) ->
            val node = if (range == null) xml.createTextNode(value) else xml.createElementNS(element.namespaceURI, "span").apply {
                setAttribute("begin", LyricEditTime.format(range.first))
                setAttribute("end", LyricEditTime.format(range.last))
                textContent = value
            }
            element.insertBefore(node, anchor)
        }
        return true
    }

    fun tokens(text: String, mode: TimingSplit, japanese: Boolean = TimingPronunciation.containsKana(text)): List<String> {
        val result = mutableListOf<String>()
        val parts = when (mode) {
            TimingSplit.PRONUNCIATION -> TimingPronunciation.pieces(text, japanese).asSequence().map(TimingPronunciation.Piece::text)
            TimingSplit.WHITESPACE -> whitespace.findAll(text).map(MatchResult::value)
            TimingSplit.CJK -> units.findAll(text).flatMap { match ->
                if (cjkRun.matches(match.value)) cjkCharacter.findAll(match.value).map(MatchResult::value)
                else sequenceOf(match.value)
            }
        }
        for (value in parts) {
            if (punctuation.matches(value)) {
                val gap = result.lastOrNull()?.takeIf { it.isBlank() && '\n' !in it && '\r' !in it }
                val target = result.lastIndex - if (gap == null) 0 else 1
                if (result.getOrNull(target)?.isNotBlank() == true) {
                    if (gap != null) result.removeLast()
                    result[target] += gap.orEmpty() + value
                    continue
                }
            }
            result += value
        }
        return result
    }
}

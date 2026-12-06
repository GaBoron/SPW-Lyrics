package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.EditableLyrics
import dev.gaboron.spwlyrics.domain.TimingSplit
import org.w3c.dom.Element
import org.w3c.dom.Node

internal data class TimingTextChange(val raw: String, val message: String)

/** Add timing spans only to plain lyric rows; existing timed words and XML extensions stay intact. */
internal object TimingWordPreparation {
    private val annotations = TtmlSecondaryText.TRANSLATIONS + TtmlSecondaryText.ROMANIZATIONS + setOf("x-bg", "background")
    private const val LATIN = "[\\p{IsLatin}&&\\p{L}]\\p{M}*+"
    private const val CJK_LETTER = "[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{IsBopomofo}]"
    private const val CJK = "$CJK_LETTER\\p{M}*+"
    private const val OTHER_LETTER = "(?!$CJK_LETTER)\\p{L}\\p{M}*+"
    private val whitespace = Regex("(?U)\\s+|\\S+")
    private val latinWord = Regex("(?:$LATIN)++(?:['’](?:$LATIN)++)*+")
    private val cjkCharacter = Regex(CJK)
    private val units = Regex("(?U)${latinWord.pattern}|(?:$CJK)++|(?:$OTHER_LETTER)++|\\d+|\\s+|\\X")
    private val punctuation = Regex("\\p{P}+")

    fun prepare(base: EditableLyrics, mode: TimingSplit): TimingTextChange {
        var prepared = 0
        var skipped = 0
        val raw = TtmlEditCodec.apply(base, emptyMap()) { xml, targets ->
            base.lines.filter { it.words.isEmpty() && it.text.isNotBlank() }.forEach { line ->
                val element = targets.getValue(line.id)
                val children = (0 until element.childNodes.length).map { element.childNodes.item(it) }
                if (children.filterIsInstance<Element>().any { child -> child.localName != "br" &&
                        (0 until child.attributes.length).none { index ->
                            val attr = child.attributes.item(index)
                            (attr.localName ?: attr.nodeName) == "role" && attr.nodeValue in annotations
                        } }) {
                    skipped++
                    return@forEach
                }
                val start = LyricEditTime.parse(line.start) ?: 0L
                val end = maxOf(LyricEditTime.parse(line.end) ?: start, start)
                val batch = mutableListOf<Node>()
                fun splitBatch(anchor: Node?) {
                    if (batch.isEmpty()) return
                    val parts = tokens(batch.joinToString("") { it.nodeValue }, mode)
                    batch.forEach(element::removeChild)
                    batch.clear()
                    parts.forEach { text ->
                        val node = if (text.isBlank()) xml.createTextNode(text) else xml.createElementNS(element.namespaceURI, "span").apply {
                            setAttribute("begin", LyricEditTime.format(start))
                            setAttribute("end", LyricEditTime.format(end))
                            textContent = text
                        }
                        element.insertBefore(node, anchor)
                    }
                }
                children.forEach { child ->
                    if (child.nodeType == Node.TEXT_NODE || child.nodeType == Node.CDATA_SECTION_NODE) batch += child
                    else splitBatch(child)
                }
                splitBatch(null)
                prepared++
            }
        }
        val message = "已分词 $prepared 行。" + if (skipped > 0) " $skipped 行含扩展标记，已保留原样。" else ""
        return TimingTextChange(if (prepared == 0) base.raw else raw, message)
    }

    fun tokens(text: String, mode: TimingSplit): List<String> {
        val result = mutableListOf<String>()
        val pattern = if (mode == TimingSplit.WHITESPACE) whitespace else units
        val parts = pattern.findAll(text).flatMap { match ->
            val value = match.value
            when {
                mode == TimingSplit.CJK && cjkCharacter.containsMatchIn(value) -> cjkCharacter.findAll(value).map { it.value }.toList()
                mode == TimingSplit.ENGLISH_SYLLABLES && latinWord.matches(value) -> EnglishSyllables.split(value)
                else -> listOf(value)
            }.asSequence()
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

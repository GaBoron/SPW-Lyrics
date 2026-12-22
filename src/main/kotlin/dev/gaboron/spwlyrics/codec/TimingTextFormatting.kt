package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.EditableLyrics
import dev.gaboron.spwlyrics.domain.TimingTextFormat
import dev.gaboron.spwlyrics.telemetry.Telemetry
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.util.Locale

/** Formats lyric text in place so timed spans, ruby annotations and secondary lyrics keep their structure. */
internal object TimingTextFormatting {
    private val excludedRoles = TtmlSecondaryText.TRANSLATIONS + TtmlSecondaryText.ROMANIZATIONS +
        setOf("x-bg", "background", "x-rt", "x-rt-before", "x-rt-after")
    private val letter = Regex("\\p{L}")
    private val contraction = Regex("(?i)(?<=\\p{IsLatin})([ \\t]*['’][ \\t]*)(?=(?:s|m|d|t|re|ve|ll)\\b)")
    private val beforePunctuation = Regex("(?<=\\p{IsLatin}|\\d)[ \\t]+(?=[,.;:!?]+(?:[ \\t]|\\p{IsLatin}|$))")
    private val afterPunctuation = Regex("(?<=[\\p{IsLatin}\\d])[,:;!?]+([ \\t]*)(?=\\p{IsLatin})")
    private val afterPeriod = Regex("(?<=\\p{IsLatin}{2})\\.([ \\t]*)(?=[A-Z][a-z])")
    private val protectedText = Regex("(?i)(?:\\b(?:[a-z][a-z0-9+.-]*://|www\\.)[^\\s<>]+|[\\w.%+-]+@[\\w.-]+\\.[a-z]{2,})")

    private val fullwidth = ('!'..'~').filter { it in "!\"#%&'()*,-./:;?@[\\]_{}" }
        .associateWith { if (it == '.') '。' else (it.code + 0xFEE0).toChar() }
    private val halfwidth = fullwidth.entries.associate { (ascii, wide) -> wide to ascii } +
        mapOf('．' to '.', '、' to ',', '“' to '"', '”' to '"', '‘' to '\'', '’' to '\'')

    fun format(base: EditableLyrics, format: TimingTextFormat): TimingTextChange {
        var changed = 0
        val raw = TtmlEditCodec.apply(base, emptyMap()) { _, targets ->
            targets.values.forEach { row ->
                val nodes = lyricTextNodes(row)
                val before = nodes.map { it?.nodeValue }
                when (format) {
                    TimingTextFormat.CAPITALIZE_LINE -> rewrite(nodes) { text ->
                        listOfNotNull(letter.find(text)?.let { TextEdit(it.range, it.value.uppercase(Locale.ROOT)) })
                    }
                    TimingTextFormat.ENGLISH_PUNCTUATION -> {
                        rewrite(nodes) { text -> contraction.findAll(text).map { TextEdit(it.range, "'") }.toList() }
                        rewrite(nodes) { text -> beforePunctuation.findAll(text).map { TextEdit(it.range, "") }.toList() }
                        rewrite(nodes) { text ->
                            val protectedRanges = protectedText.findAll(text).map { it.range }.toList()
                            (afterPunctuation.findAll(text) + afterPeriod.findAll(text))
                                .filter { match -> protectedRanges.none { match.range.first in it } }
                                .mapNotNull { match ->
                                    val gap = checkNotNull(match.groups[1])
                                    if (gap.value == " ") null else TextEdit(gap.range, " ")
                                }
                                .sortedBy { it.range.first }.toList()
                        }
                    }
                    TimingTextFormat.FULLWIDTH_PUNCTUATION -> convert(nodes, fullwidth)
                    TimingTextFormat.HALFWIDTH_PUNCTUATION -> convert(nodes, halfwidth)
                }
                if (nodes.map { it?.nodeValue } != before) changed++
            }
        }
        if (changed > 0) Telemetry.textFormat()
        return TimingTextChange(if (changed == 0) base.raw else raw, "已调整 $changed 行歌词的文本格式。")
    }

    // A null node represents a line break. Match across timed spans, with breaks blocking punctuation rules.
    private fun lyricTextNodes(row: Element): List<Node?> = buildList {
        fun visit(node: Node) {
            if (node is Element && node !== row) {
                val role = (0 until node.attributes.length).asSequence().map { node.attributes.item(it) }
                    .firstOrNull { (it.localName ?: it.nodeName) == "role" }?.nodeValue
                if (role in excludedRoles || node.localName in setOf("rt", "rp")) return
                if (node.localName == "br") {
                    add(null)
                    return
                }
            }
            if (node.nodeType == Node.TEXT_NODE || node.nodeType == Node.CDATA_SECTION_NODE) add(node)
            else for (index in 0 until node.childNodes.length) visit(node.childNodes.item(index))
        }
        visit(row)
    }

    private fun convert(nodes: List<Node?>, table: Map<Char, Char>) {
        nodes.filterNotNull().forEach { node ->
            node.nodeValue = buildString { node.nodeValue.forEach { append(table[it] ?: it) } }
        }
    }

    private data class TextEdit(val range: IntRange, val replacement: String)

    private fun rewrite(nodes: List<Node?>, findEdits: (String) -> List<TextEdit>) {
        val text = nodes.joinToString("") { it?.nodeValue ?: "\n" }
        val edits = findEdits(text)
        var start = 0
        var nextEdit = 0
        for (node in nodes) {
            val value = node?.nodeValue ?: "\n"
            val end = start + value.length
            if (node != null && nextEdit < edits.size && edits[nextEdit].range.first <= end) {
                var cursor = 0
                node.nodeValue = buildString {
                    while (nextEdit < edits.size) {
                        val (range, replacement) = edits[nextEdit]
                        if (range.first >= end && !(range.isEmpty() && range.first == end)) break
                        val offset = (range.first - start).coerceAtLeast(0)
                        append(value, cursor, offset)
                        if (range.first >= start) append(replacement)
                        cursor = (range.last + 1 - start).coerceIn(0, value.length)
                        if (range.last + 1 > end) break
                        nextEdit++
                    }
                    append(value, cursor, value.length)
                }
            }
            start = end
        }
    }
}

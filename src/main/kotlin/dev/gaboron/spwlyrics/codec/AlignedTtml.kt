package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import org.w3c.dom.Element
import org.w3c.dom.Node

/** Patch only the singing text. The original DOM owns credits, agent keys, styles and secondary tracks. */
internal fun alignedTtml(original: LyricsDocument, aligned: LyricsDocument): String {
    require(aligned.lines.size == original.lines.size) { "生成结果与原歌词行数不一致。" }
    if (original.rawTtml == null) return MetadataTtmlWriter.write(aligned)
    val base = TtmlEditCodec.open(original)
    // TtmlCodec returns playback order; the editor uses XML paths in document order.
    // Bind repeated lines by their original time, never by the new acoustic timestamps.
    val rows = base.lines.filter { it.text.isNotBlank() }
        .sortedBy { LyricEditTime.parse(it.start) ?: Long.MAX_VALUE }
        .groupBy { it.background to it.text.visible() }.mapValues { ArrayDeque(it.value) }
    return TtmlEditCodec.apply(base, emptyMap()) { _, targets ->
        original.lines.forEachIndexed { index, before ->
            val after = aligned.lines[index]
            val row = rows[before.background to before.text.visible()]?.removeFirstOrNull()
            if (before.sourceCredit || before.background || before == after || after.words.isEmpty()) return@forEachIndexed
            require(row != null && before.text == after.text && !after.background) {
                "第 ${index + 1} 行与原 TTML 正文不一致，已停止生成。"
            }
            targets.getValue(row.id).applyAlignment(after)
        }
    }
}

private fun String.visible() = filterNot(Char::isWhitespace)

private val protectedRoles = TtmlSecondaryText.TRANSLATIONS + TtmlSecondaryText.ROMANIZATIONS +
    setOf("x-bg", "background", "x-rt", "x-rt-before", "x-rt-after")

private fun Element.applyAlignment(line: LyricLine) {
    val textNodes = mutableListOf<Node>()
    val containers = mutableListOf<Element>()
    var start = requireNotNull(line.startMs)
    var end = requireNotNull(line.effectiveEndMs())
    fun collect(node: Node) {
        if (node.nodeType == Node.TEXT_NODE || node.nodeType == Node.CDATA_SECTION_NODE) {
            if (node.nodeValue.isNotBlank()) textNodes += node
            return
        }
        if (node !is Element) return
        val role = node.getAttributeNS("http://www.w3.org/ns/ttml#metadata", "role")
            .ifBlank { node.getAttribute("role") }.lowercase()
        if (role in protectedRoles) {
            // The new main vocal must not clip a longer, independently timed background or translation.
            fun include(child: Element) {
                child.ttmlTime("begin")?.let { start = minOf(start, it) }
                val finish = child.ttmlTime("end") ?: child.ttmlTime("dur")?.let { duration ->
                    child.ttmlTime("begin")?.plus(duration)
                }
                if (finish != null) end = maxOf(end, finish)
                for (i in 0 until child.childNodes.length) (child.childNodes.item(i) as? Element)?.let(::include)
            }
            include(node)
            return
        }
        if (node.localName == "span") containers += node
        for (i in 0 until node.childNodes.length) collect(node.childNodes.item(i))
    }
    collect(this)
    val words = line.words.filterNot { it.text.isBlank() }
    require(words.isNotEmpty() && textNodes.joinToString("") { it.nodeValue.visible() } ==
        words.joinToString("") { it.text.visible() }) { "逐字文本与原 TTML 不匹配，已保留原歌词。" }
    containers.forEach { container ->
        // Old timings would otherwise bound the new spans. Keep all style and extension attributes.
        container.removeAttribute("begin")
        container.removeAttribute("end")
        container.removeAttribute("dur")
    }
    setAttribute("begin", LyricEditTime.format(start))
    setAttribute("end", LyricEditTime.format(end))
    removeAttribute("dur")
    addTimedSpans(textNodes, words)
}

private fun Element.ttmlTime(name: String): Long? {
    val raw = getAttribute(name).takeIf(String::isNotBlank) ?: return null
    return LyricEditTime.parse(if (raw.last().isDigit() && ':' !in raw) "${raw}s" else raw)
}

/** Intersect token boundaries with DOM text boundaries. A word crossing a style change is split in place. */
private fun addTimedSpans(nodes: List<Node>, words: List<LyricWord>) {
    val intervals = words.map { TimingTextPiece(it.text.visible(), it.startMs..it.endMs) }
    val pieces = mutableListOf<Pair<Node, String>>()
    var word = 0
    var remaining = intervals.first().text.length
    for (node in nodes) {
        val value = node.nodeValue
        var first = 0
        for (i in value.indices) {
            if (value[i].isWhitespace()) continue
            if (remaining == 0) {
                if (first < i) pieces += node to value.substring(first, i)
                first = i
                remaining = intervals[++word].text.length
            }
            remaining--
        }
        pieces += node to value.substring(first)
    }
    val times = TimingWordRanges.project(
        intervals, pieces.map { it.second.visible() }, words.first().startMs, words.last().endMs, hasWordTimes = true,
    )
    pieces.forEachIndexed { index, (node, text) ->
        val xml = node.ownerDocument
        val parent = node.parentNode
        val range = times[index].times
        val span = if (range == null) xml.createTextNode(text) else xml.createElementNS(parent.namespaceURI, "span").apply {
            setAttribute("begin", LyricEditTime.format(range.first))
            setAttribute("end", LyricEditTime.format(range.last))
            textContent = text
        }
        parent.insertBefore(span, node)
    }
    nodes.forEach { it.parentNode.removeChild(it) }
}

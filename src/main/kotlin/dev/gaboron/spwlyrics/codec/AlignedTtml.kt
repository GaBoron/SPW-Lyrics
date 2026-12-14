package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.EditableLyricLine
import dev.gaboron.spwlyrics.domain.EditableLyrics
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import org.w3c.dom.Element
import org.w3c.dom.Node

internal class SecondaryTimingConflict(val affected: List<Int>) : IllegalArgumentException(
    "生成后的时间会改变第 ${affected.joinToString("、") { (it + 1).toString() }} 行对应的翻译或音译，已保留原歌词。",
)

/** Patch only the singing text. The original DOM owns credits, agent keys, styles and secondary tracks. */
internal fun alignedTtml(original: LyricsDocument, aligned: LyricsDocument): String {
    require(aligned.lines.size == original.lines.size) { "生成结果与原歌词行数不一致。" }
    if (original.rawTtml == null) return MetadataTtmlWriter.write(aligned)
    val base = TtmlEditCodec.open(original)
    val rows = original.alignmentRows(base)
    var hasSeparateTracks = false
    val rendered = TtmlEditCodec.apply(base, emptyMap()) { xml, targets ->
        val paragraphs = xml.getElementsByTagNameNS("*", "p")
        hasSeparateTracks = (0 until paragraphs.length).any { i ->
            val p = paragraphs.item(i) as Element
            val role = p.getAttributeNS("http://www.w3.org/ns/ttml#metadata", "role")
                .ifBlank { p.getAttribute("role") }.lowercase()
            role in TtmlSecondaryText.TRANSLATIONS || role in TtmlSecondaryText.ROMANIZATIONS
        }
        original.lines.forEachIndexed { index, before ->
            val after = aligned.lines[index]
            val row = rows[index]
            if (before.sourceCredit || before.background || before == after || after.words.isEmpty()) return@forEachIndexed
            require(row != null && before.text == after.text && !after.background) {
                "第 ${index + 1} 行与原 TTML 正文不一致，已停止生成。"
            }
            targets.getValue(row.id).applyAlignment(after)
        }
    }
    if (hasSeparateTracks) {
        // Standalone cues are linked by time, not the DOM. A shifted primary cue can lose
        // or steal a nearby translation even if the secondary XML did not change at all.
        // Compare by stable editor row ID, since playback positions can reorder.
        val reopened = TtmlCodec().parse(rendered, original.source)
        val reopenedRows = reopened.alignmentRows(TtmlEditCodec.openRaw(rendered))
        val attachments = reopened.lines.zip(reopenedRows).mapNotNull { (line, row) ->
            row?.id?.let { it to (line.translation to line.romanization) }
        }.toMap()
        val affected = original.lines.indices.filter { index ->
            val line = original.lines[index]
            val row = rows[index]
            !line.background && !line.sourceCredit && line.text.isNotBlank() &&
                (row == null || attachments[row.id] != (line.translation to line.romanization))
        }
        if (affected.isNotEmpty()) throw SecondaryTimingConflict(affected)
    }
    return rendered
}

/** Playback rows use time order, editor rows use XML order. Bind on the original clock.
 * Explicit singers must not exchange equal-text cues, even at the same timestamp.
 * Rows without a local agent can inherit one from a parent div, available only in the editor. */
internal fun LyricsDocument.alignmentRows(base: EditableLyrics): List<EditableLyricLine?> {
    val ordered = base.lines.filter { it.text.isNotBlank() }
        .sortedBy { LyricEditTime.parse(it.start) ?: Long.MAX_VALUE }
    val anyVoice = ordered.groupBy { it.background to it.text.visible() }.mapValues { ArrayDeque(it.value) }
    // Playback only exposes an agent written on the paragraph itself. Don't let an
    // explicit singer consume an identically timed cue inheriting that same singer.
    val localAgents = if (lines.any { !it.background && it.agent.isNullOrBlank() } &&
        lines.any { !it.background && !it.agent.isNullOrBlank() }) TtmlEditCodec.localAgents(base) else emptyMap()
    val byVoice = ordered.groupBy { Triple(it.background, it.text.visible(), localAgents[it.id] ?: it.agent) }
        .mapValues { ArrayDeque(it.value) }
    val consumed = mutableSetOf<Int>()
    val result = MutableList<EditableLyricLine?>(lines.size) { null }
    val order = compareBy<IndexedValue<LyricLine>> { it.value.startMs ?: Long.MAX_VALUE }
        .thenBy { it.value.agent.isNullOrBlank() }
    for ((index, line) in lines.withIndex().sortedWith(order)) {
        val key = line.text.visible()
        val choices = if (line.agent.isNullOrBlank()) anyVoice[line.background to key]
            else byVoice[Triple(line.background, key, line.agent)]
        if (choices == null) continue
        while (choices.isNotEmpty()) {
            val row = choices.removeFirst()
            if (!consumed.add(row.id)) continue
            result[index] = row
            break
        }
    }
    return result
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
    // Some TTML sources time only a start or end. The editor cannot expose that as
    // a full word interval, but removing its one endpoint would still overwrite data.
    require(containers.none { span ->
        span.textContent.orEmpty().isNotBlank() && (0 until span.attributes.length).any { i ->
            val attr = span.attributes.item(i)
            (attr.localName ?: attr.nodeName) in setOf("begin", "end", "dur")
        }
    }) { "原 TTML 正文已有逐字时间标记，已保留原歌词。" }
    setAttribute("begin", LyricEditTime.format(start))
    setAttribute("end", LyricEditTime.format(end))
    removeAttribute("dur")
    addTimedSpans(textNodes, words)
}

private fun Element.ttmlTime(name: String): Long? {
    val raw = getAttribute(name).replace(',', '.').takeIf(String::isNotBlank) ?: return null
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

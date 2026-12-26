package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import org.w3c.dom.Element
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Builds TTML for non-TTML sources; existing XML is formatted without rebuilding its lyric nodes. */
internal object MetadataTtmlWriter {
    private const val TT = "http://www.w3.org/ns/ttml"
    private const val TTM = "http://www.w3.org/ns/ttml#metadata"
    private const val AMLL = "http://www.example.com/ns/amll"

    fun write(source: LyricsDocument, preserveRows: Boolean = false): String {
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument()
        fun Element.child(name: String, namespace: String = TT): Element = xml.createElementNS(namespace, name).also(::appendChild)
        fun Element.time(name: String, value: Long?) {
            value?.let { setAttribute(name, LyricEditTime.format(it.coerceAtLeast(0))) }
        }
        val root = xml.createElementNS(TT, "tt").also(xml::appendChild)
        root.setAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, "xmlns:ttm", TTM)
        root.setAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, "xmlns:amll", AMLL)
        root.setAttributeNS(XMLConstants.XML_NS_URI, "xml:space", "preserve")
        val metadata = root.child("head").child("metadata")
        if (!preserveRows) source.metadata.forEach { (key, values) -> values.forEach { value ->
            metadata.child("amll:meta", AMLL).apply { setAttribute("key", key); setAttribute("value", value) }
        } }
        val agents = source.lines.mapNotNull { it.agent }.distinct().mapIndexed { index, value -> value to "v${index + 1}" }.toMap()
        agents.forEach { (name, id) -> metadata.child("ttm:agent", TTM).apply {
            setAttributeNS(XMLConstants.XML_NS_URI, "xml:id", id); setAttribute("type", "person")
            if (preserveRows) child("ttm:name", TTM).textContent = name
        } }
        val body = root.child("body").child("div")
        val rows = source.lines.map { line ->
            body.child("p").apply {
                time("begin", line.startMs)
                time("end", if (preserveRows) line.endMs else line.effectiveEndMs())
                if (preserveRows && line.background) setAttributeNS(TTM, "ttm:role", "x-bg")
                if (line.sourceCredit) setAttributeNS(TTM, "ttm:role", "x-credit")
                agents[line.agent]?.let { setAttributeNS(TTM, "ttm:agent", it) }
                var cursor = 0
                line.words.forEach { word ->
                    val index = line.text.indexOf(word.text, cursor)
                    require(index >= cursor && (preserveRows || word.text.isNotEmpty())) { "逐字文本与歌词正文不一致，无法转换 TTML。" }
                    appendChild(xml.createTextNode(line.text.substring(cursor, index)))
                    child("span").apply { time("begin", word.startMs); time("end", word.endMs); textContent = word.text }
                    cursor = index + word.text.length
                }
                appendChild(xml.createTextNode(line.text.substring(cursor)))
                listOf("x-translation" to line.translation, "x-roman" to line.romanization).forEach { (role, text) ->
                    if (text != null && (preserveRows || text.isNotBlank())) {
                        child("span").apply {
                            setAttributeNS(TTM, "ttm:role", role)
                            textContent = text
                        }
                    }
                }
            }
        }
        if (!preserveRows) TtmlBackgroundRows.arrange(rows.zip(source.lines).map { (element, line) ->
            TtmlBackgroundRows.Row(element, line.background)
        })
        return TtmlXmlDocument.write(xml)
    }

    /** Read only our flat, xml:space="preserve" output. Native TTML uses TtmlCodec's merging rules. */
    fun readPreservedRows(raw: String): List<LyricLine> {
        val xml = TtmlXmlDocument.parse(raw)
        fun elements(namespace: String, name: String): List<Element> {
            val nodes = xml.getElementsByTagNameNS(namespace, name)
            return List(nodes.length) { nodes.item(it) as Element }
        }
        val names = elements(TTM, "agent").associate { it.getAttributeNS(XMLConstants.XML_NS_URI, "id") to it.textContent }
        fun Element.time(name: String) = LyricEditTime.parse(getAttribute(name))
        return elements(TT, "p").map { row ->
            val words = mutableListOf<LyricWord>()
            val text = StringBuilder()
            var translation: String? = null
            var romanization: String? = null
            for (i in 0 until row.childNodes.length) {
                val node = row.childNodes.item(i)
                if (node !is Element) {
                    text.append(node.textContent)
                    continue
                }
                when (node.getAttributeNS(TTM, "role")) {
                    "x-translation" -> translation = node.textContent
                    "x-roman" -> romanization = node.textContent
                    else -> {
                        words += LyricWord(requireNotNull(node.time("begin")), requireNotNull(node.time("end")), node.textContent)
                        text.append(node.textContent)
                    }
                }
            }
            val role = row.getAttributeNS(TTM, "role")
            LyricLine(
                row.time("begin"), row.time("end"), text.toString(), words, translation, romanization,
                background = role == "x-bg", agent = names[row.getAttributeNS(TTM, "agent")], sourceCredit = role == "x-credit",
            )
        }
    }
}

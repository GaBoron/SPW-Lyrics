package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsSource
import org.w3c.dom.Element
import org.w3c.dom.Node

private val lrcRedTrackUrl = Regex("""https://lrc\.red/s/[A-Z]{2}[A-Z0-9]{3}[0-9]{7}""")
private val unisonSongUrl = Regex("""https://unison\.betterlyrics\.org/song/[A-Za-z0-9_-]{1,64}""")
private val unisonCuratorUrl = Regex("""https://unison\.betterlyrics\.org/curator/[A-Za-z0-9_-]{1,128}""")

data class LyricsAttributionLink(val label: String, val url: String)

internal fun LyricsDocument.lrcRedSourceUrl(): String? =
    metadata["source_url"]?.firstOrNull(lrcRedTrackUrl::matches).takeIf { source == LyricsSource.APPLE }

internal fun LyricsDocument.sourceAttributionLinks(): List<LyricsAttributionLink> = when (source) {
    LyricsSource.APPLE -> lrcRedSourceUrl()?.let { listOf(LyricsAttributionLink("歌词来源 · lrc.red", it)) }.orEmpty()
    LyricsSource.UNISON -> buildList {
        metadata["source_url"]?.firstOrNull(unisonSongUrl::matches)?.let {
            add(LyricsAttributionLink("Lyrics from Unison", it))
        }
        val curatorName = metadata["submitter_name"]?.firstOrNull()?.trim()?.takeIf(String::isNotEmpty)
        val curatorUrl = metadata["submitter_url"]?.firstOrNull(unisonCuratorUrl::matches)
        if (curatorName != null && curatorUrl != null) {
            add(LyricsAttributionLink("提交者 · $curatorName", curatorUrl))
        }
    }
    else -> emptyList()
}

/** Removes only the synthetic paragraph written by previous versions, preserving the source metadata. */
internal fun LyricsDocument.removeLegacyLrcRedCredit(): LyricsDocument {
    val url = lrcRedSourceUrl() ?: return this
    val credit = "lrc.red · $url"
    if (lines.none { it.sourceCredit && it.text == credit }) return this
    val updated = rawTtml?.let { raw ->
        val xml = TtmlXmlDocument.parse(raw)
        val paragraphs = xml.getElementsByTagNameNS("http://www.w3.org/ns/ttml", "p")
        val matches = (0 until paragraphs.length).map { paragraphs.item(it) as Element }.filter {
            it.getAttributeNS("http://www.w3.org/ns/ttml#metadata", "role") == "x-credit" && it.textContent == credit
        }
        matches.forEach { paragraph ->
            val group = paragraph.parentNode
            group.removeChild(paragraph)
            if (group.localName == "div" && (0 until group.childNodes.length).all {
                val child = group.childNodes.item(it)
                child.nodeType == Node.TEXT_NODE && child.nodeValue.isBlank()
            }) {
                group.parentNode.removeChild(group)
            }
        }
        TtmlXmlDocument.write(xml)
    }
    return copy(lines = lines.filterNot { it.sourceCredit && it.text == credit }, rawTtml = updated)
}

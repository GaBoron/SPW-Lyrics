package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * Parses PetitLyrics WSY/LSY XML and plain UTF-8 lyrics.
 * Proprietary encrypted binary containers (`MHDROBJT`) are intentionally rejected without decryption.
 */
internal object PetitLyricsWsyCodec {
    fun parseXml(xml: String, source: LyricsSource = LyricsSource.PETITLYRICS): LyricsDocument? {
        val trimmed = xml.trim().removePrefix("\uFEFF")
        if (!trimmed.startsWith("<")) return null
        val document = runCatching { TtmlXmlDocument.parse(trimmed) }.getOrNull() ?: return null
        val lineNodes = document.getElementsByTagName("line")
        val lines = mutableListOf<LyricLine>()

        for (i in 0 until lineNodes.length) {
            val lineElement = lineNodes.item(i) as? Element ?: continue
            val wordNodes = lineElement.getElementsByTagName("word")
            val words = mutableListOf<LyricWord>()
            for (j in 0 until wordNodes.length) {
                val wordElement = wordNodes.item(j) as? Element ?: continue
                val startMs = parseTimeMs(
                    wordElement.getAttribute("starttime").ifBlank { childText(wordElement, "starttime") },
                ) ?: continue
                val endMs = parseTimeMs(
                    wordElement.getAttribute("endtime").ifBlank { childText(wordElement, "endtime") },
                ) ?: startMs
                val wordText = childText(wordElement, "wordstring").ifEmpty { wordElement.textContent.orEmpty() }
                if (wordText.isNotEmpty() && startMs >= 0L) {
                    words += LyricWord(startMs, maxOf(startMs, endMs), wordText)
                }
            }

            val lineText = childText(lineElement, "linestring")
                .ifBlank { words.joinToString("") { it.text } }
            if (lineText.isBlank()) continue
            val startMs = parseTimeMs(lineElement.getAttribute("starttime")) ?: words.firstOrNull()?.startMs
            val endMs = parseTimeMs(lineElement.getAttribute("endtime")) ?: words.lastOrNull()?.endMs
            lines += LyricLine(
                startMs = startMs,
                endMs = if (startMs != null && endMs != null && endMs >= startMs) endMs else null,
                text = lineText,
                words = words,
            )
        }

        if (lines.isEmpty()) return null
        return LyricsDocument(source, LyricsFormat.LRC, lines)
    }

    fun parsePlain(text: String, source: LyricsSource = LyricsSource.PETITLYRICS): LyricsDocument? {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n')
            .lineSequence()
            .map(String::trimEnd)
            .filter(String::isNotBlank)
            .map { LyricLine(text = it) }
            .toList()
        return lines.takeIf { it.isNotEmpty() }?.let { LyricsDocument(source, LyricsFormat.PLAIN, it) }
    }

    private fun childText(parent: Element, tagName: String): String {
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && node.nodeName == tagName) {
                return node.textContent.orEmpty()
            }
        }
        return ""
    }

    private fun parseTimeMs(raw: String): Long? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        value.toLongOrNull()?.let { return it }
        val match = Regex("""^(\d+):(\d{2})(?:\.(\d{1,3}))?$""").matchEntire(value) ?: return null
        val minutes = match.groupValues[1].toLongOrNull() ?: return null
        val seconds = match.groupValues[2].toLongOrNull() ?: return null
        val fraction = match.groupValues[3]
        val millis = when (fraction.length) {
            0 -> 0L
            1 -> fraction.toLong() * 100L
            2 -> fraction.toLong() * 10L
            else -> fraction.take(3).toLong()
        }
        return minutes * 60_000L + seconds * 1_000L + millis
    }
}

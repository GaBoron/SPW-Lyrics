package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricsDocument
import org.w3c.dom.Element

/** Applies an offset to a copy; cached/source timelines always remain unchanged. */
object LyricsTimingOffset {
    /** SPW accepts a single string. Shift absolute timestamps on a playback copy, keeping dur and metadata. */
    fun playbackTtml(raw: String, delayMs: Int): String {
        if (delayMs == 0) return raw
        val xml = TtmlXmlDocument.parse(raw)
        val codec = TtmlCodec()
        val elements = xml.getElementsByTagName("*")
        for (index in 0 until elements.length) {
            val element = elements.item(index) as Element
            for (name in listOf("begin", "end")) {
                val time = codec.parseTime(element.getAttribute(name)) ?: continue
                element.setAttribute(name, LyricEditTime.format(shiftTime(time, delayMs)))
            }
        }
        return TtmlXmlDocument.write(xml)
    }

    private fun shiftTime(value: Long, delayMs: Int): Long =
        if (delayMs > 0 && value > Long.MAX_VALUE - delayMs) Long.MAX_VALUE
        else (value + delayMs).coerceAtLeast(0)

    fun shift(document: LyricsDocument, delayMs: Int): LyricsDocument {
        if (delayMs == 0) return document
        fun shiftTime(value: Long) = shiftTime(value, delayMs)
        return document.copy(lines = document.lines.map { line ->
            line.copy(
                startMs = line.startMs?.let(::shiftTime),
                endMs = line.endMs?.let(::shiftTime),
                words = line.words.map { word -> word.copy(startMs = shiftTime(word.startMs), endMs = shiftTime(word.endMs)) },
            )
        })
    }
}

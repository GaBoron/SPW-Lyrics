package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.EditableLyricLine

/** Source offsets are matched in lyric order, so repeated words retain their own timing cursor. */
internal class TimingWordAlignment private constructor(val ranges: List<IntRange?>, val gaps: List<String>) {
    companion object {
        fun from(line: EditableLyricLine): TimingWordAlignment? {
            var offset = 0
            val gaps = mutableListOf<String>()
            val ranges = line.words.map { word ->
                val text = word.text.trim()
                if (text.isEmpty()) {
                    gaps += ""
                    null
                } else {
                    val knownRange = word.textRange
                    val start = if (knownRange == null) line.text.indexOf(text, offset) else {
                        if (knownRange.count() != text.length || !line.text.startsWith(text, knownRange.first)) return null
                        knownRange.first
                    }
                    if (start < offset) return null
                    gaps += line.text.substring(offset, start)
                    offset = start + text.length
                    start until offset
                }
            }
            return TimingWordAlignment(ranges, gaps + line.text.substring(offset))
        }
    }
}

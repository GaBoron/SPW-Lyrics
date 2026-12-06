package dev.gaboron.spwlyrics.codec

import java.util.Locale
import java.util.zip.GZIPInputStream

/** Written syllable boundaries checked against North American English pronunciations. */
internal object EnglishSyllables {
    private val divisions by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/syllables/en-us.txt.gz"))
        GZIPInputStream(stream).bufferedReader(Charsets.US_ASCII).useLines { lines ->
            lines.associate { marked ->
                var offset = 0
                val ends = marked.split('-').map { part ->
                    offset += part.length
                    offset
                }.toIntArray()
                marked.replace("-", "") to ends
            }
        }
    }

    fun split(word: String): List<String> {
        if ('\'' in word || '’' in word) return listOf(word)
        val lower = word.lowercase(Locale.ROOT)
        if (lower.length != word.length) return listOf(word)
        val ends = divisions[lower] ?: return listOf(word)
        var start = 0
        return ends.map { end ->
            val syllable = word.substring(start, end)
            start = end
            syllable
        }
    }
}

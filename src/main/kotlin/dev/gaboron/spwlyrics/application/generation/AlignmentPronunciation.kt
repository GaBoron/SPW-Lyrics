package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.codec.TimingPronunciation
import java.text.Normalizer

/** A display span and its acoustic spelling. Only the spelling is ever normalized. */
internal data class AlignmentUnit(val text: String, val reading: String) {
    val pauseAfter = text.any { it.isWhitespace() || it in ",.?!;:…—-~，。？！；：、～" }
}

internal object AlignmentPronunciation {
    // Grouping characters by their first tone-free reading keeps just one string per syllable.
    private val mandarin by lazy {
        val data = checkNotNull(javaClass.getResourceAsStream("/syllables/zh-cn.txt")) { "缺少汉字读音表。" }
        data.bufferedReader().useLines { lines ->
            buildMap {
                for (line in lines) {
                    val reading = line.substringBefore(' ')
                    line.substringAfter(' ').codePoints().forEach { put(it, reading) }
                }
            }
        }
    }

    fun units(text: String, language: String? = null): List<AlignmentUnit> {
        val japanese = when (language) {
            null, "", "auto" -> TimingPronunciation.containsKana(text)
            else -> language == "ja"
        }
        val pieces = TimingPronunciation.pieces(text, japanese, splitEnglish = false)
        // Keep punctuation and gaps with the previous word (or the first word for a prefix).
        // They do not emit phonemes and must not introduce extra artificial CTC targets.
        val units = mutableListOf<AlignmentUnit>()
        var from = 0
        var previous: String? = null
        for (piece in pieces) {
            val reading = piece.reading ?: readingOf(piece.text)
            if (reading.isEmpty()) continue
            if (previous != null) {
                units += AlignmentUnit(text.substring(from, piece.start), previous)
                from = piece.start
            }
            previous = reading
        }
        if (text.isNotEmpty()) units += AlignmentUnit(text.substring(from), previous.orEmpty())
        return units
    }

    private fun readingOf(text: String): String {
        val first = text.codePointAt(0)
        if (Character.UnicodeScript.of(first) == Character.UnicodeScript.HAN) return mandarin[first].orEmpty()
        if (Character.UnicodeScript.of(first) != Character.UnicodeScript.LATIN) return ""
        return Normalizer.normalize(text, Normalizer.Form.NFKD).lowercase()
            .replace('’', '\'').filter { it in 'a'..'z' || it == '\'' }
    }
}

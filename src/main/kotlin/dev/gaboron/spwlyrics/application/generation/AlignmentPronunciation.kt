package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.codec.TimingPronunciation
import java.text.Normalizer

/** A display span and its acoustic spelling. Only the spelling is ever normalized. */
internal data class AlignmentUnit(
    val text: String,
    val reading: String,
    val alternate: String? = null,
) {
    // Leading decoration belongs to the first display span, not to the pause following it.
    private val suffix = text.takeLastWhile { !it.isLetterOrDigit() }
    val phraseBreak = hasPhraseBreak(text)
    val pauseAfter = phraseBreak || suffix.any(Char::isWhitespace)
}

internal fun hasPhraseBreak(text: String) =
    text.takeLastWhile { !it.isLetterOrDigit() }.any { it in ",.?!;:…—-~，。？！；：、～" }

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
        var alternate: String? = null
        val auto = language.isNullOrEmpty() || language == "auto"
        for (piece in pieces) {
            val reading = piece.reading ?: readingOf(piece.text)
            if (reading.isEmpty()) {
                // An unknown letter is not punctuation and cannot inherit a neighbour's timing.
                if (piece.text.codePoints().anyMatch { Character.isLetter(it) }) return listOf(AlignmentUnit(text, ""))
                continue
            }
            if (previous != null) {
                units += AlignmentUnit(text.substring(from, piece.start), previous, alternate)
                from = piece.start
            }
            previous = reading
            // Kana elsewhere in the line must not force a Mandarin span into Japanese. A local
            // alternative competes on the tensor, retaining the original dictionary boundaries.
            alternate = if (auto && japanese && piece.reading != null && piece.text.codePoints().allMatch {
                    Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN && it in mandarin
                }) {
                piece.text.codePoints().toArray().joinToString("") { mandarin.getValue(it) }.takeUnless { it == reading }
            } else null
        }
        if (text.isNotEmpty()) units += AlignmentUnit(text.substring(from), previous.orEmpty(), alternate)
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

package dev.gaboron.spwlyrics.codec

import com.atilika.kuromoji.ipadic.Tokenizer
import dev.gaboron.spwlyrics.domain.EditableLyricLine
import dev.gaboron.spwlyrics.domain.TimingJapaneseMode

/** The same dictionary boundaries drive preview, resegmentation and selection in the original lyric. */
internal object JapaneseTiming {
    private val tokenizer by lazy { Tokenizer() }
    private val kana = Regex("[\\p{IsHiragana}\\p{IsKatakana}ｦ-ﾟ]")
    private val japaneseScript = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}ｦ-ﾟ]")

    data class Piece(val start: Int, val text: String, val reading: String? = null) {
        private val end get() = start + text.length
        val romaji get() = reading?.let(KanaRomaji::convert)

        fun intersects(range: IntRange) = start <= range.last && end > range.first

        fun romanize(range: IntRange): String? {
            val kana = reading ?: return null
            val from = readingOffset((range.first - start).coerceAtLeast(0), kana) ?: return null
            val to = readingOffset((range.last + 1 - start).coerceAtMost(text.length), kana) ?: return null
            if (from >= to || !KanaRomaji.isBoundary(kana, from) || !KanaRomaji.isBoundary(kana, to)) return null
            return KanaRomaji.convert(kana.substring(from, to))
        }

        private fun readingOffset(offset: Int, reading: String): Int? {
            if (offset == 0) return 0
            if (offset == text.length) return reading.length
            val prefix = KanaRomaji.katakana(text.substring(0, offset))
            if (prefix.all(KanaRomaji::isKana) && reading.startsWith(prefix)) return prefix.length
            val suffix = KanaRomaji.katakana(text.substring(offset))
            if (suffix.all(KanaRomaji::isKana) && reading.endsWith(suffix)) return reading.length - suffix.length
            // The dictionary reading for a kanji compound cannot safely be divided among its characters.
            return null
        }
    }

    fun likelyJapanese(lines: List<EditableLyricLine>): Boolean =
        lines.any { it.language.isJapanese() || it.language == null && kana.containsMatchIn(it.text) }

    fun show(line: EditableLyricLine, mode: TimingJapaneseMode, songIsJapanese: Boolean): Boolean =
        japaneseScript.containsMatchIn(line.text) && when (mode) {
            TimingJapaneseMode.OFF -> false
            TimingJapaneseMode.ON -> true
            TimingJapaneseMode.AUTO -> line.language.isJapanese() || line.language == null && songIsJapanese
        }

    private fun String?.isJapanese() = this?.substringBefore('-')?.equals("ja", ignoreCase = true) == true

    fun pieces(text: String): List<Piece> {
        if (!japaneseScript.containsMatchIn(text)) return emptyList()
        return buildList {
            var end = 0
            for (token in tokenizer.tokenize(text)) {
                val start = token.position
                val surface = token.surface
                if (start < end || !text.startsWith(surface, start)) return emptyList()
                if (start > end) add(Piece(end, text.substring(end, start)))
                val reading = if (token.partOfSpeechLevel1 == "助詞") token.pronunciation else token.reading
                val source = if (reading == "*") surface else reading
                val kana = KanaRomaji.katakana(source).takeIf { value -> value.all(KanaRomaji::isKana) }
                add(Piece(start, surface, kana))
                end = start + surface.length
            }
            if (end < text.length) add(Piece(end, text.substring(end)))
        }
    }

    fun wordReadings(ranges: List<IntRange?>, pieces: List<Piece>): List<String?> = ranges.map { range ->
        range?.let {
            val overlapping = pieces.filter { piece -> piece.reading != null && piece.intersects(range) }
            val readings = overlapping.mapNotNull { piece -> piece.romanize(range) }
            readings.takeIf { it.isNotEmpty() && it.size == overlapping.size }?.joinToString(" ")
        }
    }
}

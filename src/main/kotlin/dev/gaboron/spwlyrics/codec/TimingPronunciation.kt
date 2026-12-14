package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.EditableLyricLine

/** Dispatches script runs independently, retaining the original offsets in multilingual lyrics. */
internal object TimingPronunciation {
    private const val JAPANESE_SCRIPT = "[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}ｦ-ﾟー]"
    private const val HANGUL = "\\p{IsHangul}"
    private const val LATIN = "[\\p{IsLatin}&&\\p{L}]\\p{M}*+"
    private val kana = Regex("[\\p{IsHiragana}\\p{IsKatakana}ｦ-ﾟ]")
    private val han = Regex("(?:\\p{IsHan}\\p{M}*)+")
    private val japanese = Regex("(?:$JAPANESE_SCRIPT\\p{M}*)+")
    private val korean = Regex("(?:$HANGUL\\p{M}*)+")
    private val latin = Regex("(?:$LATIN)++(?:['’](?:$LATIN)++)*+")
    private val grapheme = Regex("\\X")
    private val other = "(?:(?!$JAPANESE_SCRIPT|$HANGUL)\\p{L}\\p{M}*)+"
    private val runs = Regex("(?U)${japanese.pattern}|${korean.pattern}|${latin.pattern}|$other|\\d+|\\s+|\\X")

    data class Piece(val start: Int, val text: String, val reading: String? = null) {
        val end get() = start + text.length
    }

    fun likelyJapanese(lines: List<EditableLyricLine>): Boolean = lines.any { isJapanese(it, false) }
    fun containsKana(text: String): Boolean = kana.containsMatchIn(text)

    fun isJapanese(line: EditableLyricLine, songIsJapanese: Boolean): Boolean {
        val language = line.language?.substringBefore('-')
        return if (language != null) language.equals("ja", ignoreCase = true)
        else containsKana(line.text) || (songIsJapanese && !korean.containsMatchIn(line.text))
    }

    fun canShow(text: String, useJapanese: Boolean): Boolean =
        containsKana(text) || korean.containsMatchIn(text) || (useJapanese && japanese.containsMatchIn(text))

    fun pieces(
        text: String,
        useJapanese: Boolean = containsKana(text),
        splitEnglish: Boolean = true,
    ): List<Piece> = buildList {
        for (match in runs.findAll(text)) {
            val word = match.value
            val offset = match.range.first
            val pieces = when {
                japanese.matches(word) -> if (useJapanese || containsKana(word)) japanesePieces(word)
                else splitCharacters(word)
                korean.matches(word) -> KoreanTiming.pieces(word)
                splitEnglish && latin.matches(word) -> {
                    var position = 0
                    EnglishSyllables.split(word).map { syllable ->
                        Piece(position, syllable).also { position += syllable.length }
                    }
                }
                else -> emptyList()
            }
            if (pieces.isEmpty()) add(Piece(offset, word))
            else pieces.forEach { add(it.copy(start = offset + it.start)) }
        }
    }

    private fun splitCharacters(text: String, offset: Int = 0): List<Piece> =
        grapheme.findAll(text).map { Piece(offset + it.range.first, it.value) }.toList()

    private fun japanesePieces(word: String): List<Piece> {
        val pieces = JapaneseTiming.pieces(word).ifEmpty { listOf(Piece(0, word)) }
        return buildList {
            var start = 0
            while (start < pieces.size) {
                val first = pieces[start]
                if (!han.matches(first.text)) {
                    add(first)
                    start++
                    continue
                }

                var end = start + 1
                while (end < pieces.size && han.matches(pieces[end].text) && pieces[end - 1].end == pieces[end].start) end++
                val run = pieces.subList(start, end)
                if (run.none { it.reading != null }) addAll(splitCharacters(word.substring(first.start, run.last().end), first.start))
                else {
                    var pendingStart: Int? = null
                    for (piece in run) {
                        if (piece.reading == null) {
                            if (pendingStart == null) pendingStart = piece.start
                        } else {
                            pendingStart?.let { add(Piece(it, word.substring(it, piece.start))) }
                            pendingStart = null
                            add(piece)
                        }
                    }
                    pendingStart?.let { add(Piece(it, word.substring(it, run.last().end))) }
                }
                start = end
            }
        }
    }

    fun wordReadings(ranges: List<IntRange?>, pieces: List<Piece>): List<String?> = ranges.map { range ->
        if (range == null) return@map null
        val overlapping = pieces.filter { it.reading != null && it.start <= range.last && it.end > range.first }
        if (overlapping.isEmpty() || overlapping.any { it.start < range.first || it.end - 1 > range.last }) null
        else overlapping.joinToString(" ") { checkNotNull(it.reading) }
    }
}

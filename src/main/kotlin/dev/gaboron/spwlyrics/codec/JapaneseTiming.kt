package dev.gaboron.spwlyrics.codec

import com.atilika.kuromoji.ipadic.Tokenizer

/** Splits a dictionary reading wherever its kana boundary has a corresponding source boundary. */
internal object JapaneseTiming {
    private val tokenizer by lazy { Tokenizer() }
    private val grapheme = Regex("\\X")

    private fun readingOffset(text: String, reading: String, offset: Int): Int? {
        if (offset == 0) return 0
        if (offset == text.length) return reading.length
        val prefix = KanaRomaji.katakana(text.substring(0, offset))
        if (prefix.all(KanaRomaji::isKana) && reading.startsWith(prefix)) return prefix.length
        val suffix = KanaRomaji.katakana(text.substring(offset))
        if (suffix.all(KanaRomaji::isKana) && reading.endsWith(suffix)) return reading.length - suffix.length
        // The dictionary reading for a kanji compound cannot safely be divided among its characters.
        return null
    }

    private fun split(start: Int, text: String, reading: String?): List<TimingPronunciation.Piece> {
        if (reading.isNullOrEmpty()) return listOf(TimingPronunciation.Piece(start, text))
        val pieces = mutableListOf<TimingPronunciation.Piece>()
        var sourceStart = 0
        var readingStart = 0
        for (character in grapheme.findAll(text)) {
            val sourceEnd = character.range.last + 1
            val readingEnd = readingOffset(text, reading, sourceEnd) ?: continue
            if (readingEnd <= readingStart || !KanaRomaji.isBoundary(reading, readingEnd)) continue
            val romaji = KanaRomaji.convert(reading.substring(readingStart, readingEnd)) ?: continue
            pieces += TimingPronunciation.Piece(start + sourceStart, text.substring(sourceStart, sourceEnd), romaji)
            sourceStart = sourceEnd
            readingStart = readingEnd
        }
        return if (sourceStart == text.length) pieces
        else listOf(TimingPronunciation.Piece(start, text, KanaRomaji.convert(reading)))
    }

    fun pieces(text: String): List<TimingPronunciation.Piece> {
        return buildList {
            var end = 0
            var pending: Source? = null
            fun emit(source: Source) { addAll(split(source.start, source.text, source.kana)) }
            for (token in tokenizer.tokenize(text)) {
                val start = token.position
                val surface = token.surface
                val tokenEnd = start + surface.length
                if (start < end || !text.startsWith(surface, start) ||
                    text.getOrNull(start)?.isLowSurrogate() == true || text.getOrNull(tokenEnd)?.isLowSurrogate() == true) {
                    return emptyList()
                }
                val reading = if (token.partOfSpeechLevel1 == "助詞") token.pronunciation else token.reading
                val source = if (reading == "*") surface else reading
                val kana = KanaRomaji.katakana(source).takeIf { value -> value.all(KanaRomaji::isKana) }
                val previous = pending
                // The consonant after a small tsu can fall in the next dictionary token, as in 歌っ + て.
                pending = if (start == end && previous != null && previous.kana?.endsWith('ッ') == true && !kana.isNullOrEmpty()) {
                    Source(previous.start, previous.text + surface, previous.kana + kana)
                } else {
                    previous?.let(::emit)
                    if (start > end) add(TimingPronunciation.Piece(end, text.substring(end, start)))
                    Source(start, surface, kana)
                }
                end = tokenEnd
            }
            pending?.let(::emit)
            if (end < text.length) add(TimingPronunciation.Piece(end, text.substring(end)))
        }
    }

    private data class Source(val start: Int, val text: String, val kana: String?)
}

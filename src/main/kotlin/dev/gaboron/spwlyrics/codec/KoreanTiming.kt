package dev.gaboron.spwlyrics.codec

import java.text.Normalizer

/** Hangul syllable blocks stay aligned while common sound changes carry across adjacent blocks. */
internal object KoreanTiming {
    private val grapheme = Regex("\\X")
    private val initials = listOf("g", "kk", "n", "d", "tt", "r", "m", "b", "pp", "s", "ss", "", "j", "jj", "ch", "k", "t", "p", "h")
    private val vowels = listOf("a", "ae", "ya", "yae", "eo", "e", "yeo", "ye", "o", "wa", "wae", "oe", "yo",
        "u", "wo", "we", "wi", "yu", "eu", "ui", "i")
    private val finals = listOf("", "k", "k", "k", "n", "n", "n", "t", "l", "k", "m", "l", "l", "l", "p", "l",
        "m", "p", "p", "t", "t", "ng", "t", "t", "k", "t", "p", "t")
    private val beforeVowel = listOf("", "g", "kk", "s", "n", "j", "", "d", "r", "g", "m", "b", "s", "t", "p", "",
        "m", "b", "s", "s", "ss", "", "j", "ch", "k", "t", "p", "")
    private val retained = mapOf(3 to "k", 5 to "n", 6 to "n", 9 to "l", 10 to "l", 11 to "l", 12 to "l",
        13 to "l", 14 to "l", 15 to "l", 18 to "p", 21 to "ng")
    private val aspirated = mapOf("g" to "k", "d" to "t", "b" to "p", "j" to "ch")

    private class Syllable(val initial: Int, val vowel: Int, val final: Int) {
        var onset = initials[initial]
        var coda = finals[final]
        fun romanize() = onset + vowels[vowel] + coda
    }

    fun pieces(text: String): List<TimingPronunciation.Piece> {
        val blocks = grapheme.findAll(text).toList()
        val sounds = blocks.map { block ->
            val char = Normalizer.normalize(block.value, Normalizer.Form.NFC).singleOrNull()
                ?.takeIf { it in '가'..'힣' } ?: return@map null
            val index = char - '가'
            Syllable(index / 588, (index / 28) % 21, index % 28)
        }
        for (i in 1 until sounds.size) {
            val left = sounds[i - 1] ?: continue
            val right = sounds[i] ?: continue
            connect(left, right)
        }
        return blocks.zip(sounds) { block, sound ->
            TimingPronunciation.Piece(block.range.first, block.value, sound?.romanize())
        }
    }

    private fun connect(left: Syllable, right: Syllable) {
        if (left.final == 0) return
        if (right.initial == 11) { // ㅇ is silent at the start of a syllable.
            left.coda = retained[left.final].orEmpty()
            right.onset = when {
                right.vowel == 20 && left.final == 7 -> "j"
                right.vowel == 20 && (left.final == 13 || left.final == 25) -> "ch"
                else -> beforeVowel[left.final]
            }
            return
        }
        if (left.final == 6 || left.final == 15 || left.final == 27) {
            aspirated[right.onset]?.let {
                left.coda = retained[left.final].orEmpty()
                right.onset = it
                return
            }
        }
        if (right.initial == 18) {
            val onset = when (left.final) {
                1, 2, 24 -> "k"
                7, 25 -> if (right.vowel == 20) "ch" else "t"
                17, 26 -> "p"
                22, 23 -> "ch"
                else -> null
            }
            if (onset != null) {
                left.coda = ""
                right.onset = onset
                return
            }
        }
        if ((left.coda == "l" && right.onset == "n") || (left.coda == "n" && right.onset == "r")) {
            left.coda = "l"
            right.onset = "l"
            return
        }
        if (right.onset == "r" && left.coda in setOf("k", "t", "p", "m", "ng")) right.onset = "n"
        if (right.onset == "n" || right.onset == "m") left.coda = when (left.coda) {
            "k" -> "ng"
            "t" -> "n"
            "p" -> "m"
            else -> left.coda
        }
    }
}

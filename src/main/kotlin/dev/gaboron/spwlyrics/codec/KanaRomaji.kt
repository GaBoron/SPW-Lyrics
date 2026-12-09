package dev.gaboron.spwlyrics.codec

import java.text.Normalizer

/** Converts a kana reading into Latin letters without changing offsets in the original lyric. */
internal object KanaRomaji {
    private val syllables = """
        ア:a イ:i ウ:u エ:e オ:o ァ:a ィ:i ゥ:u ェ:e ォ:o
        カ:ka キ:ki ク:ku ケ:ke コ:ko ガ:ga ギ:gi グ:gu ゲ:ge ゴ:go
        サ:sa シ:shi ス:su セ:se ソ:so ザ:za ジ:ji ズ:zu ゼ:ze ゾ:zo
        タ:ta チ:chi ツ:tsu テ:te ト:to ダ:da ヂ:ji ヅ:zu デ:de ド:do
        ナ:na ニ:ni ヌ:nu ネ:ne ノ:no
        ハ:ha ヒ:hi フ:fu ヘ:he ホ:ho バ:ba ビ:bi ブ:bu ベ:be ボ:bo パ:pa ピ:pi プ:pu ペ:pe ポ:po
        マ:ma ミ:mi ム:mu メ:me モ:mo ヤ:ya ユ:yu ヨ:yo ャ:ya ュ:yu ョ:yo
        ラ:ra リ:ri ル:ru レ:re ロ:ro ワ:wa ヮ:wa ヰ:wi ヱ:we ヲ:o ン:n ヴ:vu
        キャ:kya キュ:kyu キョ:kyo ギャ:gya ギュ:gyu ギョ:gyo
        シャ:sha シュ:shu シェ:she ショ:sho ジャ:ja ジュ:ju ジェ:je ジョ:jo
        チャ:cha チュ:chu チェ:che チョ:cho ヂャ:ja ヂュ:ju ヂョ:jo
        ニャ:nya ニュ:nyu ニョ:nyo ヒャ:hya ヒュ:hyu ヒョ:hyo ビャ:bya ビュ:byu ビョ:byo
        ピャ:pya ピュ:pyu ピョ:pyo ミャ:mya ミュ:myu ミョ:myo リャ:rya リュ:ryu リョ:ryo
        イェ:ye ウィ:wi ウェ:we ウォ:wo ヴァ:va ヴィ:vi ヴェ:ve ヴォ:vo ヴュ:vyu
        ファ:fa フィ:fi フェ:fe フォ:fo フュ:fyu ティ:ti テュ:tyu ディ:di デュ:dyu
        トゥ:tu ドゥ:du ツァ:tsa ツィ:tsi ツェ:tse ツォ:tso
        クァ:kwa クィ:kwi クェ:kwe クォ:kwo グァ:gwa スィ:si ズィ:zi
    """.trim().split(Regex("\\s+")).associate { pair -> pair.substringBefore(':') to pair.substringAfter(':') }

    fun katakana(text: String): String = buildString {
        Normalizer.normalize(text, Normalizer.Form.NFKC).forEach { char ->
            append(if (char in 'ぁ'..'ゖ') char + ('ァ' - 'ぁ') else char)
        }
    }

    fun isKana(char: Char): Boolean = char in 'ァ'..'ヺ' || char == 'ー'

    fun isBoundary(reading: String, offset: Int): Boolean = offset == 0 || offset == reading.length ||
        (reading[offset] !in "ァィゥェォャュョヮー" && reading[offset - 1] != 'ッ')

    fun convert(reading: String): String? {
        val result = StringBuilder()
        var cursor = 0
        while (cursor < reading.length) {
            val kana = reading[cursor]
            when (kana) {
                'ッ' -> {
                    val next = reading.getOrNull(cursor + 1)?.toString()?.let(syllables::get) ?: return null
                    result.append(if (next.startsWith("ch")) 't' else next.first().takeUnless { it in "aeiou" } ?: return null)
                }
                'ー' -> result.append(result.lastOrNull()?.takeIf { it in "aeiou" } ?: return null)
                'ン' -> {
                    result.append('n')
                    if (reading.getOrNull(cursor + 1)?.let { it in "アイウエオヤユヨ" } == true) result.append('\'')
                }
                else -> {
                    val pair = reading.substring(cursor, minOf(cursor + 2, reading.length))
                    val combined = syllables[pair].takeIf { pair.length == 2 }
                    if (combined != null) {
                        result.append(combined)
                        cursor++
                    } else result.append(syllables[kana.toString()] ?: return null)
                }
            }
            cursor++
        }
        return result.toString().takeIf(String::isNotEmpty)
    }
}

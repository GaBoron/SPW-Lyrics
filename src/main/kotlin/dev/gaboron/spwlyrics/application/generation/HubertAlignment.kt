package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.codec.TimingPronunciation

/** One internal symbol per dictionary phone, independent of the displayed spelling. */
internal data class PhoneEvidence(
    val graph: List<List<ReadingEdge>>,
    val kinds: Map<Char, Dwell>,
    val edges: DoubleArray,
    val times: LongArray,
)

internal class HubertLexicon(
    private val vocab: Map<String, Int>,
    private val dictionaries: Map<String, Map<String, String>>,
) {
    val labels = vocab.values.distinct().filter { it > 0 }.associateBy { it.toChar() }
    val kinds = vocab.entries.associate { (phone, id) ->
        val sound = phone.substringAfter('/').trimStart('_').lowercase()
        id.toChar() to when {
            sound.isNotEmpty() && sound.first() in "aeiou" || sound == "v" -> Dwell.VOWEL
            else -> Dwell.of(sound.firstOrNull() ?: 't')
        }
    }

    fun graph(units: List<AlignmentUnit>, japanese: Boolean): List<List<ReadingEdge>>? {
        val graph = units.indices.map { i ->
            val unit = units[i]
            val first = unit.text.firstOrNull(Char::isLetter) ?: return null
            val script = Character.UnicodeScript.of(first.code)
            pronunciationEdges(units, i).mapNotNull { edge ->
                val lang = when (script) {
                    Character.UnicodeScript.LATIN -> "en"
                    Character.UnicodeScript.HAN -> if (japanese && edge.spelling == unit.reading) "ja" else "zh"
                    Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> "ja"
                    else -> return null
                }
                val dict = dictionaries.getValue(lang)
                val raw = if (lang == "ja") kana(edge.spelling, dict) else dict[edge.spelling]
                val symbols = StringBuilder()
                for (phone in raw?.split(' ') ?: return@mapNotNull null) {
                    val id = vocab["$lang/$phone"] ?: return@mapNotNull null
                    if (id != 0) symbols.append(id.toChar())
                }
                if (symbols.isEmpty()) null else ReadingEdge(symbols.toString(), edge.penalty)
            }.distinctBy { it.spelling }.ifEmpty { return null }
        }
        return graph.takeIf { it.isNotEmpty() }
    }

    private fun kana(reading: String, dict: Map<String, String>): String? {
        val result = mutableListOf<String>()
        var i = 0
        while (i < reading.length) {
            val c = reading[i]
            if (c == reading.getOrNull(i + 1) && c !in "aeioun") {
                result += dict["cl"] ?: return null
                i++
                continue
            }
            val end = (minOf(reading.length, i + 4) downTo i + 1).firstOrNull {
                reading.substring(i, it) in dict
            } ?: return null
            result += dict.getValue(reading.substring(i, end))
            i = end
        }
        return result.joinToString(" ")
    }

    fun prepare(text: String, language: String?): Pair<List<AlignmentUnit>, List<List<ReadingEdge>>>? {
        val units = AlignmentPronunciation.units(text, language)
        val japanese = language == "ja" || (language == null && TimingPronunciation.containsKana(text))
        return units to (graph(units, japanese) ?: return null)
    }
}

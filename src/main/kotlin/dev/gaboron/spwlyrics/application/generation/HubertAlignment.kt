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
                    Character.UnicodeScript.HANGUL -> "ko"
                    Character.UnicodeScript.HAN -> if (japanese && edge.spelling == unit.reading) "ja" else "zh"
                    Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> "ja"
                    else -> return null
                }
                val phones = if (lang == "ko") "en" else lang
                val dict = dictionaries.getValue(phones)
                val inferred = lang == "en" && edge.spelling !in dict
                val raw = when (lang) {
                    "en" -> dict[edge.spelling] ?: englishVariant(edge.spelling, dict)
                    "ko" -> koreanPhones(edge.spelling)
                    "ja" -> kana(edge.spelling, dict)
                    else -> dict[edge.spelling]
                }
                val symbols = StringBuilder()
                for (phone in raw?.split(' ') ?: return@mapNotNull null) {
                    if (phone == "cl") continue
                    val id = vocab["$phones/$phone"] ?: return@mapNotNull null
                    if (id != 0) symbols.append(id.toChar())
                }
                if (symbols.isEmpty()) null else ReadingEdge(symbols.toString(), edge.penalty + if (inferred) 0.8 else 0.0)
            }.distinctBy { it.spelling }.ifEmpty { return null }
        }
        return graph.takeIf { it.isNotEmpty() }
    }

    // Keep contractions and compounds as one display unit. Only use known dictionary
    // components, and let the decoder prefer a recorded pronunciation when available.
    private fun englishVariant(word: String, dict: Map<String, String>): String? {
        if (word.length !in 3..48) return null
        if (word.endsWith("in'")) dict[word.dropLast(1) + "g"]?.let { return it.removeSuffix(" ng") + " n" }
        val suffix = word.substringAfterLast('\'', "")
        val ending = when (suffix) {
            "ve" -> "v"
            "ll" -> "l"
            "d" -> "d"
            "re" -> "r"
            "s" -> "z"
            else -> null
        }
        if (ending != null) dict[word.substringBeforeLast('\'')]?.let { return "$it $ending" }
        val plain = word.replace("'", "")
        dict[plain]?.let { return it }
        for (split in 3..plain.length - 3) {
            val left = dict[plain.take(split)] ?: continue
            val right = dict[plain.drop(split)] ?: continue
            return "$left $right"
        }
        return null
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

// The model has no Korean head. Approximate the contextual Hangul reading with its
// closest available phones. The ordinary acoustic rejection rules still apply.
private val hangulReading = Regex("(kk|tt|pp|ss|jj|ch|[gndrmbsjktphl]?)(yae|yeo|wae|ae|ya|eo|ye|wa|oe|yo|wo|we|wi|yu|eu|ui|[aeoui])(ng|[kntlmp]?)")
private val consonants = mapOf(
    "kk" to "k", "tt" to "t", "pp" to "p", "ss" to "s", "jj" to "jh", "j" to "jh", "h" to "hh",
)
private val nuclei = mapOf(
    "a" to "aa", "ae" to "ae", "ya" to "y aa", "yae" to "y ae", "eo" to "ah", "e" to "eh",
    "yeo" to "y ah", "ye" to "y eh", "o" to "ow", "wa" to "w aa", "wae" to "w ae", "oe" to "w eh",
    "yo" to "y ow", "u" to "uw", "wo" to "w ah", "we" to "w eh", "wi" to "w iy", "yu" to "y uw",
    "eu" to "uh", "ui" to "uh iy", "i" to "iy",
)

private fun koreanPhones(reading: String): String? {
    val (initial, vowel, final) = hangulReading.matchEntire(reading)?.destructured ?: return null
    return listOf(consonants[initial] ?: initial, nuclei.getValue(vowel), final)
        .filter(String::isNotEmpty).joinToString(" ")
}

/** Search the lyric interval again before abandoning a line or consuming a neighbour.
 * Uses the same tensor and the original clock. No resampling or interpolated timestamps.
 */
internal fun recoverSungLine(
    frames: Array<FloatArray>,
    labels: Map<Char, Int>,
    units: List<AlignmentUnit>,
    phones: PhoneEvidence,
    expected: Long?,
    range: LongRange?,
    signal: GenerationSignal?,
    tempo: Double,
    checkActive: () -> Unit,
): List<AcousticMatch> {
    val start = phones.times.indexOfFirst { it >= (range?.first ?: Long.MIN_VALUE) }
    val end = phones.times.indexOfLast { it <= (range?.last ?: Long.MAX_VALUE) }
    if (start < 0 || end - start < units.size) return emptyList()
    val local = phones.copy(edges = phones.edges.copyOfRange(start, end), times = phones.times.copyOfRange(start, end + 1))
    val samples = frames.copyOfRange(start, end)
    val matches = decodePronunciations(samples, 0, labels, units, local.times.first(),
        (local.times.last() - local.times.first()).toDouble(), expected, checkActive, signal, tempo,
        phones = local, completeLine = true)
    if (matches.isEmpty()) return emptyList()
    val order = orderSupport(labels, 0, checkActive, samples, matches.first().readings)
    return matches.map { match ->
        val confidence = match.confidence * (0.65 + 0.35 * order)
        match.copy(confidence = confidence, cost = (1 - confidence / 100 + 0.07 +
            (match.cost - matches.first().cost).coerceAtLeast(0.0)).coerceIn(0.0, 1.0))
    }
}

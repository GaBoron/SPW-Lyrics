package dev.gaboron.spwlyrics.application.generation

/** Each edge consumes exactly one display unit; only the spelling participates in MMS alignment. */
internal data class ReadingEdge(val spelling: String, val penalty: Double)

private val polyphones = mapOf(
    '行' to "xing hang", '乐' to "le yue", '樂' to "le yue", '重' to "zhong chong",
    '长' to "chang zhang", '長' to "chang zhang", '还' to "hai huan", '還' to "hai huan",
    '得' to "de dei", '的' to "de di", '地' to "di de", '了' to "le liao",
    '着' to "zhe zhao zhuo", '藏' to "cang zang", '都' to "dou du", '朝' to "chao zhao",
    '曾' to "ceng zeng", '单' to "dan shan", '给' to "gei ji",
    '弹' to "tan dan", '降' to "jiang xiang", '觉' to "jue jiao",
)

private val collocations = mapOf(
    "银行" to "hang", "銀行" to "hang", "行业" to "hang", "行業" to "hang", "旅行" to "xing",
    "音乐" to "yue", "音樂" to "yue", "乐器" to "yue", "快乐" to "le", "快樂" to "le",
    "重新" to "chong", "重复" to "chong", "重逢" to "chong", "重要" to "zhong",
    "长大" to "zhang", "長大" to "zhang", "成长" to "zhang", "长夜" to "chang",
    "归还" to "huan", "还有" to "hai", "了解" to "liao", "睡觉" to "jiao",
    "朝阳" to "zhao", "首都" to "du", "西藏" to "zang", "弹琴" to "tan",
)

/** Bounded alternatives reconnect after the unit, never forming a cartesian product across a line. */
internal fun pronunciationEdges(units: List<AlignmentUnit>, index: Int): List<ReadingEdge> {
    val unit = units[index]
    val base = unit.reading
    if (base.isEmpty()) return emptyList()
    val candidates = mutableMapOf(base to 0.0)
    fun add(spelling: String, cost: Double) {
        if (spelling.isNotEmpty()) candidates[spelling] = minOf(candidates[spelling] ?: cost, cost)
    }

    unit.alternate?.let { add(it, 0.45) }
    val first = unit.text.firstOrNull(Char::isLetter)
    val variants = polyphones[first]?.split(' ')
    // Do not apply Mandarin context hints to kana/kanji words carrying their own Japanese reading.
    if (variants != null && (base in variants || unit.alternate in variants)) {
        val before = units.getOrNull(index - 1)?.text?.lastOrNull()
        val after = units.getOrNull(index + 1)?.text?.firstOrNull()
        val preferred = collocations["$before$first"] ?: collocations["$first$after"]
        if (preferred in variants && preferred != base) candidates[base] = 0.5
        for (spelling in variants) add(spelling, if (spelling == preferred) 0.0 else 0.6)
    }

    // MMS spells Latin runs as graphemes. Apostrophes and doubled letters are often not emitted.
    if (first != null && Character.UnicodeScript.of(first.code) == Character.UnicodeScript.LATIN) {
        if ('\'' in base) add(base.replace("'", ""), 0.4)
        if (base.endsWith("ing") && base.length > 3) add(base.dropLast(1), 0.9)
        val reduced = base.filterIndexed { i, ch -> i == 0 || ch != base[i - 1] }
        if (reduced != base) add(reduced, 0.8)
        if (base.endsWith('e') && base.length > 3) add(base.dropLast(1), 1.1)
        // Reductions can span a space but not a punctuation break. Keep both display spans.
        val following = units.getOrNull(index + 1)?.reading?.takeUnless { unit.phraseBreak }
        val previous = units.getOrNull(index - 1)?.takeUnless { it.phraseBreak }?.reading
        val next = following?.firstOrNull()
        if (base.length > 2 && next != null && base.last() == next && next !in "aeiou") add(base.dropLast(1), 1.2)
        when (base) {
            "going" -> if (following == "to") add("gon", 0.75)
            "want" -> if (following == "to") add("wan", 0.75)
            "to" -> when (previous) {
                "going", "want" -> add("na", 0.75)
                "got" -> add("ta", 0.75)
            }
            "cannot" -> add("cant", 0.9)
            "because" -> add("cuz", 1.4)
            "you" -> add("ya", 1.1)
            "and" -> add("an", 1.0)
        }
    }
    return candidates.entries.sortedBy { it.value }.take(4).map { ReadingEdge(it.key, it.value) }
}

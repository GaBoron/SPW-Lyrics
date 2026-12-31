package dev.gaboron.spwlyrics.domain

import com.github.houbb.opencc4j.util.ZhConverterUtil
import java.text.Normalizer
import kotlin.math.max

object TextNormalizer {
    private val versionRegex = Regex(
        """(?i)(?:\bofficial\s*(?:video|audio|mv)\b|\blyrics?\s*video\b|\blive\b|现场版?|\bremix\b|混音版?|リミックス|ライブ版?|演唱会版?|現場版?|\bremaster(?:ed)?\b|\bacoustic\b|\borganic\s*version\b|\bcover\b|\binstrumental\b|\binst\.?(?=\s|$|[\])）】])|\boff\s*vocal\b|\bkaraoke\b|纯?伴奏|和声伴奏|纯音乐|无人声|消音|翻唱|完整版|\bradio\s*edit\b|\bsped\s*up\b|\bslowed\b|\bdemo\b|\btv\s*(?:size|ver\.?)\b|\ba\s*cappella\b|\bacapella\b|清唱|\bunplugged\b|钢琴版|交响版|\bdj版?|\bpiano\s*ver(?:sion)?\b|\borchestral\b|加速版|慢放|变速|升调|降调|\breprise\b)""",
    )
    private val bracketRegex = Regex("""[\[【(（].*?[\]】)）]""")
    private val punctuationRegex = Regex("""[^\p{L}\p{N}]+""")
    private val whitespaceRegex = Regex("\\s+")
    private val artistSplitRegex = Regex(
        """(?i)\s*(?:/|、|,|，|;|；|&|＆|\+|×|\||\bfeat(?:\.|\b)|\bft(?:\.|\b)|\bwith\b)\s*""",
    )

    fun normalize(value: String): String = ZhConverterUtil.toSimple(Normalizer.normalize(value, Normalizer.Form.NFKC))
        .lowercase()
        .replace(bracketRegex, " ")
        // Each run of nonletters and nondigits already becomes one space.
        .replace(punctuationRegex, " ")
        .trim()

    fun compact(value: String): String = normalize(value).replace(" ", "")

    fun removeVersionNoise(value: String): String = versionRegex.replace(value, " ")
        .replace(whitespaceRegex, " ")

    fun versionTokens(value: String): Set<String> = versionRegex.findAll(
        ZhConverterUtil.toSimple(Normalizer.normalize(value, Normalizer.Form.NFKC)).lowercase(),
    ).map { canonicalVersionToken(it.value) }.toSet()

    private fun canonicalVersionToken(raw: String): String {
        val token = raw.replace(whitespaceRegex, " ").trim().trimEnd('.')
        return when (token) {
            "live", "现场", "现场版", "ライブ", "ライブ版", "演唱会", "演唱会版" -> "live"
            "混音", "混音版", "リミックス" -> "remix"
            "cover", "翻唱" -> "cover"
            "instrumental", "inst", "off vocal", "karaoke", "伴奏", "纯伴奏", "和声伴奏", "纯音乐", "无人声", "消音" -> "instrumental"
            "remaster", "remastered" -> "remaster"
            "a cappella", "acapella", "清唱" -> "acapella"
            "piano ver", "piano version", "钢琴版" -> "piano"
            "orchestral", "交响版" -> "orchestral"
            "tv size", "tv ver" -> "tv_size"
            "dj", "dj版" -> "dj"
            "sped up", "加速版" -> "sped_up"
            "slowed", "慢放" -> "slowed"
            else -> token
        }
    }

    fun differentScripts(left: String, right: String): Boolean {
        fun scripts(text: String) = text.filter(Char::isLetter).map { Character.UnicodeScript.of(it.code) }.toSet()
        val a = scripts(left)
        val b = scripts(right)
        return a.isNotEmpty() && b.isNotEmpty() && a.none { it in b }
    }

    // Only use a parenthetical translation as a title when it changes script.
    fun titleForms(value: String): Set<String> = titleForms(value, compact(value))

    private fun titleForms(value: String, base: String): Set<String> = buildSet {
        if (base.isNotEmpty()) add(base)
        for (part in bracketRegex.findAll(value)) {
            val label = part.value.drop(1).dropLast(1)
            val alias = compact(label)
            if (alias.length >= 2 && versionTokens(label).isEmpty() &&
                differentScripts(alias, base) &&
                !label.startsWith("feat", true) && !label.startsWith("ft.", true)
            ) add(alias)
        }
    }

    fun titleSimilarity(left: String, right: String): Double {
        val a = prepare(left)
        val b = prepare(right)
        if (a.compact.isEmpty() || b.compact.isEmpty()) return 0.0
        if (a.compact == b.compact) return 1.0
        val forms = titleForms(left, a.compact)
        if (titleForms(right, b.compact).any { it in forms }) return 1.0
        return similarity(a, b)
    }

    fun differentVersionDetails(left: String, right: String): Boolean {
        fun details(title: String) = bracketRegex.findAll(title).mapNotNull { match ->
            val text = match.value.drop(1).dropLast(1)
            if (versionTokens(text).none { it in setOf("remix", "live", "cover") }) null
            else compact(removeVersionNoise(text)).takeIf(String::isNotBlank)
        }.toSet()
        return details(left) != details(right)
    }

    fun splitArtists(value: String): List<String> = value.split(artistSplitRegex)
        .map(String::trim)
        .filter(String::isNotBlank)
        .distinctBy(::compact)

    fun similarity(left: String?, right: String?): Double {
        if (left.isNullOrBlank() && right.isNullOrBlank()) return 1.0
        if (left.isNullOrBlank() || right.isNullOrBlank()) return 0.0
        return similarity(prepare(left), prepare(right))
    }

    fun prepare(value: String): PreparedText {
        val normalized = normalize(value)
        return PreparedText(
            normalized = normalized,
            compact = normalized.replace(" ", ""),
            tokens = normalized.split(' ').filter(String::isNotBlank).toSet(),
        )
    }

    fun similarity(left: PreparedText, right: PreparedText): Double {
        if (left.normalized == right.normalized || left.compact == right.compact) return 1.0

        val edit = 1.0 - levenshtein(left.compact, right.compact).toDouble() /
            max(left.compact.length, right.compact.length)
        val tokenDice = dice(left.tokens, right.tokens)
        val contains = if (left.compact.contains(right.compact) || right.compact.contains(left.compact)) {
            val short = minOf(left.compact.length, right.compact.length).toDouble()
            0.78 + 0.22 * short / max(left.compact.length, right.compact.length)
        } else {
            0.0
        }
        return maxOf(contains, edit * 0.75 + tokenDice * 0.25).coerceIn(0.0, 1.0)
    }

    /** Uses the edit-distance length bound to reject impossible matches without allocating its DP matrix. */
    fun couldReachSimilarity(left: PreparedText, right: PreparedText, minimum: Double): Boolean {
        if (left.normalized == right.normalized || left.compact == right.compact) return true
        val lengthBound = minOf(left.compact.length, right.compact.length).toDouble() /
            max(left.compact.length, right.compact.length)
        val tokenDice = dice(left.tokens, right.tokens)
        val contains = if (left.compact.contains(right.compact) || right.compact.contains(left.compact)) {
            0.78 + 0.22 * lengthBound
        } else {
            0.0
        }
        return maxOf(contains, lengthBound * 0.75 + tokenDice * 0.25) >= minimum
    }

    class PreparedText internal constructor(
        val normalized: String,
        val compact: String,
        val tokens: Set<String>,
    )

    private fun dice(left: Set<String>, right: Set<String>): Double {
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val intersection = if (left.size <= right.size) left.count { it in right } else right.count { it in left }
        return 2.0 * intersection / (left.size + right.size)
    }

    private fun levenshtein(left: String, right: String): Int {
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length
        if (right.length > left.length) return levenshtein(right, left)
        val row = IntArray(right.length + 1) { it }
        for (i in left.indices) {
            var diagonal = row[0]
            row[0] = i + 1
            for (j in right.indices) {
                val above = row[j + 1]
                row[j + 1] = minOf(
                    row[j] + 1,
                    above + 1,
                    diagonal + if (left[i] == right[j]) 0 else 1,
                )
                diagonal = above
            }
        }
        return row[right.length]
    }
}

package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TextNormalizer
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.text.Normalizer
import java.util.Locale

/** Removes source-supplied credits and title cards after timing and secondary tracks are parsed. */
object LyricsContentFilter {
    private val titleSeparator = Regex("""\s+[-–—]\s+""")
    private val chineseCreditPrefixes = listOf(
        "作词", "作詞", "作曲", "词曲", "詞曲", "编曲", "編曲", "改编", "改編",
        "制作", "製作", "监制", "監製", "音乐总监", "音樂總監", "音乐设计", "音樂設計",
        "音乐发行", "音樂發行", "音乐监制", "音樂監製", "音乐制作", "音樂製作",
        "音乐营销", "音樂營銷", "音响", "音響", "舞台总监", "舞台總監",
        "录音", "錄音", "混音", "母带", "母帶", "和声", "和聲", "和音", "人声", "人聲", "配唱",
        "吉他", "电吉他", "電吉他", "贝斯", "貝斯", "电贝司", "電貝司", "键盘", "鍵盤",
        "鼓录音", "鼓錄音", "鼓手", "架子鼓", "鼓组", "打击乐", "打擊樂", "弦乐", "弦樂",
        "第一小提琴", "第二小提琴", "小提琴", "中提琴", "大提琴", "琵琶", "二胡",
        "古筝", "古箏", "乐队", "樂隊",
        "乐团", "樂團", "乐器", "樂器", "制谱", "製譜", "原唱", "原曲", "演唱", "合唱",
        "出品", "发行", "發行", "版权", "版權", "统筹", "統籌", "策划", "策劃",
        "总策划", "總策劃", "企划", "企劃", "企 划", "执行制作", "執行製作",
        "封面", "插画", "插畫", "推广", "推廣", "音频", "音頻", "民乐", "民樂",
        "翻唱", "项目监制", "項目監製", "歌词", "歌詞", "萨克斯", "薩克斯", "长笛", "長笛",
    )
    private val shortChineseLabels = setOf("词", "詞", "曲", "鼓", "音乐", "音樂")
    private val shortRightsLabels = setOf("词", "詞", "曲")
    private val rightsSuffix = Regex("""(?i)(?:lyricist|composer|op|sp|oa|oc)""")
    private val englishCreditPrefixes = listOf(
        "lyrics", "lyricist", "music", "composer", "composed", "written", "songwriter", "arranged", "arrangement", "arranger",
        "producer", "produced", "produce", "executive produce", "sound produce", "vocal", "vocals",
        "recording", "recorded", "mixing", "mixed",
        "mastering", "mastered", "guitar", "electric guitar", "bass", "drums", "keyboard", "strings",
        "drum", "piano", "backing vocal", "backing vocals", "background vocals", "percussion",
        "violin", "viola", "cello", "saxophone", "all instruments", "pgm", "program", "programmer", "video",
        "publisher", "copyright", "label", "op", "sp",
    )
    private val creditLabels = mapOf(
        "词" to "作词", "作词" to "作词", "歌词" to "作词", "lyrics" to "作词", "lyrics by" to "作词", "lyricist" to "作词",
        "曲" to "作曲", "作曲" to "作曲", "music" to "作曲", "music by" to "作曲", "composer" to "作曲", "composed by" to "作曲",
        "词曲" to "词曲", "词曲作者" to "词曲", "词/曲" to "词曲", "曲/词" to "词曲", "作词/作曲" to "词曲",
        "作曲/作词" to "词曲", "作词作曲" to "词曲", "songwriter" to "词曲",
        "arranger" to "编曲", "arranged by" to "编曲", "arrangement" to "编曲",
        "guitar" to "吉他", "electric guitar" to "电吉他", "bass" to "贝斯", "贝司" to "贝斯",
        "drum" to "鼓", "drums" to "鼓", "架子鼓" to "鼓", "鼓手" to "鼓",
        "backing vocal" to "和声", "backing vocals" to "和声", "background vocals" to "和声",
        "percussion" to "打击乐", "keyboard" to "键盘", "piano" to "钢琴",
        "violin" to "小提琴", "viola" to "中提琴", "cello" to "大提琴",
    )

    fun clean(document: LyricsDocument, candidate: LyricsCandidate): LyricsDocument? {
        val title = TextNormalizer.compact(candidate.title)
        val artists = candidate.artists.map(TextNormalizer::compact).filter(String::isNotBlank).toSet()
        val credits = linkedSetOf<String>()
        fun collectCredit(text: String): Boolean {
            val credit = parseCredit(text) ?: return false
            credits += "${credit.first}：${credit.second}"
            return true
        }
        document.metadata["credits"].orEmpty().forEach(::collectCredit)
        var beforeLyrics = true
        val lines = document.lines.mapNotNull { line ->
            if (collectCredit(line.text) || beforeLyrics && isTitleCard(line.text, title, artists)) return@mapNotNull null
            if (line.text.isNotBlank()) beforeLyrics = false
            line.copy(
                translation = cleanSecondaryText(line.translation)?.takeUnless(::collectCredit),
                romanization = cleanSecondaryText(line.romanization)?.takeUnless(::collectCredit),
            )
        }
        val metadata = if (credits.isEmpty()) document.metadata - "credits"
            else document.metadata + ("credits" to credits.toList())
        return document.copy(lines = lines, metadata = metadata)
            .takeIf { cleaned -> cleaned.lines.any { it.text.isNotBlank() } }
    }

    fun isPlaceholderSecondaryText(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.all { ch -> ch.isWhitespace() || ch == '/' || ch == '\\' || ch == '／' || ch == '＼' }
    }

    internal fun cleanSecondaryText(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val kept = value.lineSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && !isPlaceholderSecondaryText(it) }
            .toList()
        return kept.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    internal fun creditFields(document: LyricsDocument): List<Pair<String, String>> =
        document.metadata["credits"].orEmpty().mapNotNull(::parseCredit)
            .groupBy({ it.first }, { it.second })
            .map { (role, values) -> role to values.distinct().joinToString(" / ") }

    fun isCreditLine(value: String): Boolean = parseCredit(value) != null

    private fun parseCredit(value: String): Pair<String, String>? {
        val text = value.trim()
        val colon = text.indexOfAny(charArrayOf(':', '：'))
        if (colon !in 1..48) return null
        val displayLabel = text.substring(0, colon).trim()
        val label = Normalizer.normalize(displayLabel, Normalizer.Form.NFKC)
            .trimStart('【', '[', '(').lowercase(Locale.ROOT).replace(Regex("\\s*/\\s*"), "/")
        val credit = creditLabels[label] != null || chineseCreditPrefixes.any(label::startsWith) ||
            shortChineseLabels.any { short ->
                label == short || label.startsWith("$short ") || label.startsWith("$short/") ||
                    short in shortRightsLabels && rightsSuffix.matches(label.drop(short.length))
            } ||
            englishCreditPrefixes.any { prefix ->
                label == prefix || label.startsWith("$prefix ") || label.startsWith("$prefix/") ||
                    prefix in setOf("op", "sp") && label.startsWith("$prefix-")
            }
        val names = text.substring(colon + 1).trim()
        if (!credit || names.isBlank()) return null
        return (creditLabels[label] ?: displayLabel) to names
    }

    private fun isTitleCard(text: String, title: String, artists: Set<String>): Boolean {
        if (title.isBlank() || artists.isEmpty()) return false
        return titleSeparator.findAll(text).any { separator ->
            TextNormalizer.compact(text.substring(0, separator.range.first)) == title &&
                TrackQuery.splitArtists(text.substring(separator.range.last + 1))
                    .map(TextNormalizer::compact).filter(String::isNotBlank).toSet() == artists
        }
    }
}

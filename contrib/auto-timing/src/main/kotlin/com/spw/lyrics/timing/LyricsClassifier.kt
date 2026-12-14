package com.spw.lyrics.timing

import java.util.Locale
import kotlin.math.roundToLong

internal data class LyricsClassificationResult(
    val category: LyricsCategory,
    val singingGroupCount: Int,
    val wordSyncedGroupCount: Int,
    val hasTimestamps: Boolean,
    val isTtml: Boolean = false
)

/** 歌词 5 分类器与逐行 IR 解析器（纯 JVM，无 UI 依赖）。 */
internal object LyricsClassifier {
    private val TIMESTAMP_TOKEN = Regex("""\[(\d{1,4}):(\d{1,2})(?:\.(\d{1,3}))?]""")
    private val INLINE_TIMESTAMP_TOKEN = Regex("""[<\[]((\d{1,4}):(\d{1,2})(?:\.(\d{1,3}))?)[>\]]""")
    private val LEADING_TIMESTAMP_BLOCK = Regex("""^(?:\[\d{1,4}:\d{1,2}(?:\.\d{1,3})?]\s*)+""")
    private val HEADER_TAG_LINE = Regex("""^\[([a-zA-Z]{1,12}):([^]]*)]$""")
    private val TTML_P_TAG = Regex("""<p\b[^>]*\bbegin\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val TTML_SPAN_TIMED = Regex("""<span\b[^>]*\bbegin\s*=\s*["'][^"']+["'][^>]*\bend\s*=\s*["'][^"']+["']""", RegexOption.IGNORE_CASE)

    private val PRESERVED_HEADER_KEYS = setOf("ti", "ar", "al", "by", "offset")
    private val IGNORED_HEADER_KEYS = setOf(
        "ti", "ar", "al", "by", "offset", "id", "hash", "sign", "qq", "total",
        "awlrc", "re", "ve", "tool", "encoding", "length", "kana", "roma", "tr", "t_lyric"
    )

    private val INSTRUMENTAL_KEYWORDS = listOf(
        "纯音乐，请欣赏",
        "纯音乐,请欣赏",
        "纯音乐请欣赏",
        "纯音乐",
        "没有填词",
        "此歌曲为没有填词的纯音乐",
        "no lyrics",
        "instrumental"
    )

    private val METADATA_PREFIXES = listOf(
        "作词", "作曲", "编曲", "制作人", "混音", "母带", "录音", "和声", "监制", "出品",
        "词：", "词:", "曲：", "曲:", "编：", "编:", "演唱：", "演唱:", "歌手：", "歌手:",
        "lyricist", "lyrics by", "composer", "composed by", "arranger", "arranged by",
        "producer", "produced by", "mixed by", "mastered by", "vocals by"
    )

    private val COLON_METADATA_ROLES = setOf(
        "配唱制作", "制作协力", "执行制作", "配唱", "键盘", "钢琴", "管风琴",
        "吉他", "木吉他", "电吉他", "低音吉他", "贝斯", "鼓", "爵士鼓",
        "弦乐", "弦乐编写", "长笛", "锡长笛", "小提琴", "大提琴", "萨克斯",
        "合声", "合声编写", "和声编写", "人声编辑", "音频编辑",
        "录音室", "录音师", "录音棚", "混音室", "混音师", "母带室", "母带师", "母带工程",
        "统筹", "企划", "宣发", "发行", "版权", "词曲", "op", "sp",
        "studio", "engineer", "guitar", "piano", "bass", "drums", "strings",
        "keyboard", "recording", "mixing", "mastering"
    )

    private val COLON_METADATA_PATTERN = Regex("""^([^\s:：][^:：]{0,20}?)\s*[:：]""")

    fun classify(rawText: String?): LyricsClassificationResult {
        if (rawText.isNullOrBlank()) {
            return LyricsClassificationResult(LyricsCategory.NO_LYRICS, 0, 0, hasTimestamps = false)
        }
        val cleaned = rawText.removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty()) {
            return LyricsClassificationResult(LyricsCategory.NO_LYRICS, 0, 0, hasTimestamps = false)
        }
        if (looksLikeTtml(cleaned)) {
            return classifyTtml(cleaned)
        }

        val timedLines = mutableListOf<Pair<Long, String>>()
        val plainLines = mutableListOf<String>()
        var sawAnyTimestamp = false

        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            val headerMatch = HEADER_TAG_LINE.matchEntire(line)
            if (headerMatch != null) {
                val key = headerMatch.groupValues[1].lowercase(Locale.ROOT)
                if (key in IGNORED_HEADER_KEYS) continue
            }

            val leadingMatch = LEADING_TIMESTAMP_BLOCK.find(line)
            if (leadingMatch != null) {
                sawAnyTimestamp = true
                val body = line.substring(leadingMatch.range.last + 1).trim()
                if (body.isEmpty()) continue
                val stamps = TIMESTAMP_TOKEN.findAll(leadingMatch.value).map { parseTimestampMatch(it) }.toList()
                for (ts in stamps) {
                    timedLines += ts to body
                }
            } else {
                val inlineCheck = INLINE_TIMESTAMP_TOKEN.containsMatchIn(line)
                if (inlineCheck) {
                    sawAnyTimestamp = true
                    // 处理极少数非标准首标签缺失但带行内时间的歌词
                    val first = INLINE_TIMESTAMP_TOKEN.find(line)!!
                    val ts = parseGroupTimestamp(first.groupValues[2], first.groupValues[3], first.groupValues[4])
                    timedLines += ts to line
                } else {
                    plainLines += line
                }
            }
        }

        if (timedLines.isNotEmpty()) {
            // 按时间分组（允许同时间戳下出现原文 + 翻译 + 罗马音，避免译文拉低逐字占比）
            val grouped = linkedMapOf<Long, MutableList<String>>()
            for ((ts, body) in timedLines.sortedBy { it.first }) {
                grouped.getOrPut(ts) { mutableListOf() }.add(body)
            }

            var singingGroups = 0
            var wordSyncedGroups = 0
            var instrumentalHits = 0

            for ((_, bodies) in grouped) {
                val nonEmpty = bodies.map { it.trim() }.filter { it.isNotEmpty() }
                if (nonEmpty.isEmpty()) continue
                val mainBody = nonEmpty.first()
                val strippedMain = stripInlineTimestamps(mainBody).trim()
                if (strippedMain.isEmpty()) continue
                if (isInstrumentalLine(strippedMain)) {
                    instrumentalHits++
                    continue
                }
                if (isMetadataLine(strippedMain)) continue

                singingGroups++
                if (nonEmpty.any { isWordSyncedBody(it) }) {
                    wordSyncedGroups++
                }
            }

            if (singingGroups == 0) {
                return if (instrumentalHits > 0) {
                    LyricsClassificationResult(LyricsCategory.INSTRUMENTAL, 0, 0, hasTimestamps = true)
                } else {
                    LyricsClassificationResult(LyricsCategory.NO_LYRICS, 0, 0, hasTimestamps = sawAnyTimestamp)
                }
            }

            val ratio = wordSyncedGroups.toDouble() / singingGroups.toDouble()
            val category = if (ratio >= 0.60) LyricsCategory.WORD_SYNCED else LyricsCategory.LINE_SYNCED
            return LyricsClassificationResult(
                category = category,
                singingGroupCount = singingGroups,
                wordSyncedGroupCount = wordSyncedGroups,
                hasTimestamps = true
            )
        }

        // 无时间戳文本判定
        val meaningfulPlain = plainLines.filter { !isMetadataLine(it) }
        if (meaningfulPlain.isEmpty()) {
            val hasInstrumental = plainLines.any { isInstrumentalLine(it) }
            return LyricsClassificationResult(
                if (hasInstrumental) LyricsCategory.INSTRUMENTAL else LyricsCategory.NO_LYRICS,
                0,
                0,
                hasTimestamps = false
            )
        }
        if (meaningfulPlain.size <= 2 && meaningfulPlain.any { isInstrumentalLine(it) }) {
            return LyricsClassificationResult(LyricsCategory.INSTRUMENTAL, 0, 0, hasTimestamps = false)
        }
        if (meaningfulPlain.size >= 2) {
            return LyricsClassificationResult(LyricsCategory.UNSYNCED_TEXT, meaningfulPlain.size, 0, hasTimestamps = false)
        }
        // 单行非纯音乐文本若无上下文也归入纯文本/或无歌词，按PRD“存在多行有效歌词文本”判定
        return LyricsClassificationResult(LyricsCategory.NO_LYRICS, 0, 0, hasTimestamps = false)
    }

    /** 将逐行 LRC/SPL 或 TTML 文本解析为统一 IR（保留头标签、同时间戳翻译/音译与元信息行标记）。 */
    fun parseLineSyncedToIr(rawText: String): AlignedLyricsDocument {
        val cleaned = rawText.removePrefix("\uFEFF")
        if (looksLikeTtml(cleaned.trim())) {
            return parseTtmlToIr(cleaned)
        }
        val headers = linkedMapOf<String, String>()
        data class RawEntry(val startMs: Long, val order: Int, val text: String)

        val entries = mutableListOf<RawEntry>()
        val explicitEndMarkers = mutableListOf<Long>()
        var seq = 0

        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            val headerMatch = HEADER_TAG_LINE.matchEntire(line)
            if (headerMatch != null) {
                val key = headerMatch.groupValues[1].lowercase(Locale.ROOT)
                val value = headerMatch.groupValues[2].trim()
                if (key in PRESERVED_HEADER_KEYS && value.isNotEmpty() && !headers.containsKey(key)) {
                    headers[key] = value
                }
                if (key in IGNORED_HEADER_KEYS) continue
            }

            val leadingMatch = LEADING_TIMESTAMP_BLOCK.find(line) ?: continue
            val rawBody = line.substring(leadingMatch.range.last + 1).trim()
            val cleanBody = stripInlineTimestamps(rawBody).trim()
            val stamps = TIMESTAMP_TOKEN.findAll(leadingMatch.value).map { parseTimestampMatch(it) }.toList()
            if (cleanBody.isEmpty()) {
                explicitEndMarkers += stamps
                continue
            }
            for (ts in stamps) {
                entries += RawEntry(ts, seq++, cleanBody)
            }
        }

        if (entries.isEmpty()) {
            return AlignedLyricsDocument(headers = headers, lines = emptyList())
        }

        val sorted = entries.sortedWith(compareBy<RawEntry> { it.startMs }.thenBy { it.order })
        val grouped = linkedMapOf<Long, MutableList<String>>()
        for (entry in sorted) {
            grouped.getOrPut(entry.startMs) { mutableListOf() }.add(entry.text)
        }

        val timestamps = grouped.keys.toList()
        val endMarkersSorted = explicitEndMarkers.sorted()
        val lines = mutableListOf<AlignedLyricsLine>()

        for (idx in timestamps.indices) {
            val startMs = timestamps[idx]
            val groupTexts = grouped.getValue(startMs)
            val mainText = groupTexts.first()
            val subTexts = groupTexts.drop(1)

            val translations = mutableListOf<String>()
            val romanizations = mutableListOf<String>()
            for (sub in subTexts) {
                if (looksLikeRomanization(mainText, sub)) {
                    romanizations += sub
                } else {
                    translations += sub
                }
            }

            val nextLineStart = timestamps.getOrNull(idx + 1)
            val explicitEnd = endMarkersSorted.firstOrNull { marker ->
                marker > startMs && (nextLineStart == null || marker <= nextLineStart)
            }
            val endMs = when {
                explicitEnd != null -> explicitEnd
                nextLineStart != null -> nextLineStart
                else -> startMs + 4_000L
            }.coerceAtLeast(startMs)

            lines += AlignedLyricsLine(
                startMs = startMs,
                endMs = endMs,
                cells = listOf(WordCell(startMs = startMs, endMs = endMs, text = mainText)),
                translations = translations,
                romanizations = romanizations,
                confidence = 100f,
                isMetadataLine = isMetadataLine(mainText)
            )
        }

        return AlignedLyricsDocument(headers = headers, lines = lines)
    }

    internal fun isWordSyncedBody(body: String): Boolean {
        val matches = INLINE_TIMESTAMP_TOKEN.findAll(body).toList()
        if (matches.isEmpty()) return false
        // 提取被行内时间戳切分出的非空文本段数量
        var nonEmptySegments = 0
        var cursor = 0
        for (m in matches) {
            if (m.range.first > cursor) {
                val seg = body.substring(cursor, m.range.first)
                if (seg.isNotBlank()) nonEmptySegments++
            }
            cursor = m.range.last + 1
        }
        if (cursor < body.length) {
            val tail = body.substring(cursor)
            if (tail.isNotBlank()) nonEmptySegments++
        }
        // 至少两个带时间戳切分的词/字单元才视为逐字（排除仅行尾加一个 [mm:ss.xx] 的情况）
        return nonEmptySegments >= 2 || (matches.size >= 2 && nonEmptySegments >= 1)
    }

    internal fun isMetadataLine(text: String): Boolean {
        val normalized = text.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        if (METADATA_PREFIXES.any { prefix ->
                normalized.startsWith(prefix) ||
                    normalized.startsWith("$prefix ") ||
                    normalized.startsWith("$prefix:") ||
                    normalized.startsWith("$prefix：")
            }
        ) {
            return true
        }
        val colonMatch = COLON_METADATA_PATTERN.find(normalized)
        if (colonMatch != null) {
            val role = colonMatch.groupValues[1].trim()
            if (role in COLON_METADATA_ROLES) return true
        }
        return false
    }

    internal fun isInstrumentalLine(text: String): Boolean {
        val normalized = text.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        return INSTRUMENTAL_KEYWORDS.any { normalized == it || normalized.contains(it) }
    }

    private fun parseTtmlToIr(rawTtml: String): AlignedLyricsDocument {
        val headers = linkedMapOf<String, String>()
        Regex("""<ttm:title\b[^>]*>(.*?)</ttm:title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(rawTtml)?.let { m ->
                val v = unescapeXml(m.groupValues[1].trim())
                if (v.isNotEmpty()) headers["ti"] = v
            }
        Regex("""<ttm:name\b[^>]*>(.*?)</ttm:name>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(rawTtml)?.let { m ->
                val v = unescapeXml(m.groupValues[1].trim())
                if (v.isNotEmpty()) headers["ar"] = v
            }
        Regex("""<amll:meta\b[^>]*\bkey\s*=\s*["']album["'][^>]*\bvalue\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(rawTtml)?.let { m ->
                val v = unescapeXml(m.groupValues[1].trim())
                if (v.isNotEmpty()) headers["al"] = v
            }

        val pBlockRegex = Regex("""<p\b([^>]*)>(.*?)</p>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val beginAttrRegex = Regex("""\bbegin\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val endAttrRegex = Regex("""\bend\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val roleSpanRegex = Regex(
            """<span\b[^>]*\bttm:role\s*=\s*["']([^"']+)["'][^>]*>(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val anyTagRegex = Regex("""<[^>]+>""")

        val lines = mutableListOf<AlignedLyricsLine>()
        for (pm in pBlockRegex.findAll(rawTtml)) {
            val attrs = pm.groupValues[1]
            val inner = pm.groupValues[2]
            val beginStr = beginAttrRegex.find(attrs)?.groupValues?.get(1) ?: continue
            val startMs = parseTtmlTimestampMs(beginStr) ?: continue
            val parsedEnd = endAttrRegex.find(attrs)?.groupValues?.get(1)?.let(::parseTtmlTimestampMs)

            val translations = mutableListOf<String>()
            val romanizations = mutableListOf<String>()
            val strippedRoleInner = roleSpanRegex.replace(inner) { rm ->
                val role = rm.groupValues[1].lowercase(Locale.ROOT)
                val roleText = unescapeXml(anyTagRegex.replace(rm.groupValues[2], "").trim())
                if (roleText.isNotEmpty()) {
                    when {
                        role.contains("translation") -> translations += roleText
                        role.contains("roman") -> romanizations += roleText
                    }
                }
                ""
            }
            val mainText = unescapeXml(anyTagRegex.replace(strippedRoleInner, "")).trim()
            if (mainText.isEmpty()) continue

            val endMs = (parsedEnd ?: (startMs + 3_000L)).coerceAtLeast(startMs + 200L)
            lines += AlignedLyricsLine(
                startMs = startMs,
                endMs = endMs,
                cells = listOf(WordCell(startMs = startMs, endMs = endMs, text = mainText)),
                translations = translations,
                romanizations = romanizations,
                confidence = 100f,
                isMetadataLine = isMetadataLine(mainText)
            )
        }
        return AlignedLyricsDocument(headers = headers, lines = lines)
    }

    private fun parseTtmlTimestampMs(raw: String): Long? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.endsWith("ms", ignoreCase = true)) {
            return s.dropLast(2).trim().toDoubleOrNull()?.roundToLong()
        }
        if (s.endsWith("s", ignoreCase = true)) {
            return s.dropLast(1).trim().toDoubleOrNull()?.let { (it * 1_000.0).roundToLong() }
        }
        val parts = s.split(':')
        return when (parts.size) {
            1 -> parts[0].toDoubleOrNull()?.let { (it * 1_000.0).roundToLong() }
            2 -> {
                val mins = parts[0].toLongOrNull() ?: return null
                val secs = parts[1].toDoubleOrNull() ?: return null
                (mins * 60_000L) + (secs * 1_000.0).roundToLong()
            }
            3 -> {
                val hrs = parts[0].toLongOrNull() ?: return null
                val mins = parts[1].toLongOrNull() ?: return null
                val secs = parts[2].toDoubleOrNull() ?: return null
                (hrs * 3_600_000L) + (mins * 60_000L) + (secs * 1_000.0).roundToLong()
            }
            else -> null
        }
    }

    private fun unescapeXml(text: String): String = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&amp;", "&")

    private fun stripInlineTimestamps(text: String): String =
        INLINE_TIMESTAMP_TOKEN.replace(text, "")

    private fun looksLikeTtml(text: String): Boolean =
        text.contains("<tt", ignoreCase = true) && text.contains("<p", ignoreCase = true)

    private fun classifyTtml(text: String): LyricsClassificationResult {
        val pCount = TTML_P_TAG.findAll(text).count()
        if (pCount == 0) {
            return LyricsClassificationResult(LyricsCategory.NO_LYRICS, 0, 0, hasTimestamps = false, isTtml = true)
        }
        val bodyParagraphs = Regex("""<p\b[^>]*>(.*?)</p>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(text)
            .toList()
        if (bodyParagraphs.isEmpty()) {
            return LyricsClassificationResult(LyricsCategory.LINE_SYNCED, pCount, 0, hasTimestamps = true, isTtml = true)
        }
        var wordLines = 0
        for (p in bodyParagraphs) {
            val inner = p.groupValues[1]
            val spanCount = TTML_SPAN_TIMED.findAll(inner).count()
            if (spanCount >= 2) wordLines++
        }
        val ratio = wordLines.toDouble() / bodyParagraphs.size.toDouble()
        val category = if (ratio >= 0.60) LyricsCategory.WORD_SYNCED else LyricsCategory.LINE_SYNCED
        return LyricsClassificationResult(category, bodyParagraphs.size, wordLines, hasTimestamps = true, isTtml = true)
    }

    private fun parseTimestampMatch(match: MatchResult): Long =
        parseGroupTimestamp(match.groupValues[1], match.groupValues[2], match.groupValues[3])

    private fun parseGroupTimestamp(minStr: String, secStr: String, fracStr: String): Long {
        val minutes = minStr.toLongOrNull() ?: 0L
        val seconds = secStr.toLongOrNull() ?: 0L
        val millis = when (fracStr.length) {
            0 -> 0L
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            else -> fracStr.take(3).toLongOrNull() ?: 0L
        }
        return (minutes * 60_000L) + (seconds * 1_000L) + millis
    }

    private fun looksLikeRomanization(mainText: String, subText: String): Boolean {
        val mainHasCjkOrHangul = mainText.any { isCjkOrKanaOrHangul(it) }
        if (!mainHasCjkOrHangul) return false
        val hasLetters = subText.any { it in 'a'..'z' || it in 'A'..'Z' }
        val hasCjk = subText.any { isCjk(it) || isHangul(it) }
        return hasLetters && !hasCjk
    }

    private fun isCjkOrKanaOrHangul(ch: Char): Boolean =
        isCjk(ch) || isKana(ch) || isHangul(ch)

    private fun isCjk(ch: Char): Boolean {
        val code = ch.code
        return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
    }

    private fun isKana(ch: Char): Boolean {
        val code = ch.code
        return code in 0x3040..0x309F || code in 0x30A0..0x30FF
    }

    private fun isHangul(ch: Char): Boolean {
        val code = ch.code
        return code in 0xAC00..0xD7AF || code in 0x1100..0x11FF
    }
}

/** Stage 1 PoC 辅助器：在 Stage 2 AI Worker 接入前，将逐行文本按语种规则切分并均匀赋轴，用于 SPW 实机验证 4 种输出格式与热重载。 */
internal object SyntheticTimingPoc {
    private val SMALL_OR_COMBINE_KANA = setOf(
        'ゃ', 'ゅ', 'ょ', 'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ', 'っ', 'ゎ',
        'ャ', 'ュ', 'ョ', 'ァ', 'ィ', 'ゥ', 'ェ', 'ォ', 'ッ', 'ヮ', 'ー', 'ヶ', 'ヵ'
    )

    private val ATTACH_PUNCTUATION = setOf(
        ',', '.', '!', '?', ';', ':', ')', ']', '}', '"', '\'', '…', '—', '-', '~',
        '，', '。', '！', '？', '；', '：', '、', '）', '」', '』', '》', '】', '”', '’', '～', '·'
    )

    fun tokenizeLine(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isWhitespace()) {
                if (tokens.isNotEmpty()) {
                    tokens[tokens.lastIndex] = tokens.last() + ch
                }
                i++
                continue
            }
            if (ch in ATTACH_PUNCTUATION && tokens.isNotEmpty()) {
                tokens[tokens.lastIndex] = tokens.last() + ch
                i++
                continue
            }
            if (isLatinOrDigit(ch)) {
                val start = i
                while (i < text.length && (isLatinOrDigit(text[i]) || text[i] == '\'' || text[i] == '-')) {
                    i++
                }
                while (i < text.length && text[i] == ' ') {
                    i++
                }
                tokens += text.substring(start, i)
                continue
            }
            if (isKana(ch)) {
                val sb = StringBuilder().append(ch)
                i++
                while (i < text.length && text[i] in SMALL_OR_COMBINE_KANA) {
                    sb.append(text[i])
                    i++
                }
                tokens += sb.toString()
                continue
            }
            tokens += ch.toString()
            i++
        }
        return tokens
    }

    fun synthesizeEvenWordTiming(doc: AlignedLyricsDocument): AlignedLyricsDocument {
        val timedLines = doc.lines.map { line ->
            if (line.isMetadataLine) {
                line
            } else {
                val rawText = line.plainText.trim()
                val tokens = tokenizeLine(rawText)
                if (tokens.isEmpty()) {
                    line
                } else {
                    val start = line.startMs.coerceAtLeast(0L)
                    val totalDuration = (line.endMs - start).coerceAtLeast(tokens.size * 80L)
                    val end = start + totalDuration
                    val weights = tokens.map { tok -> tok.trim().length.coerceAtLeast(1) }
                    val weightSum = weights.sum().coerceAtLeast(1)
                    var cursor = start
                    var accWeight = 0
                    val cells = tokens.mapIndexed { idx, token ->
                        accWeight += weights[idx]
                        val nextTime = if (idx == tokens.lastIndex) {
                            end
                        } else {
                            start + (totalDuration.toDouble() * accWeight / weightSum).roundToLong()
                        }.coerceAtLeast(cursor)
                        val cell = WordCell(startMs = cursor, endMs = nextTime, text = token)
                        cursor = nextTime
                        cell
                    }
                    line.copy(startMs = start, endMs = end, cells = cells)
                }
            }
        }
        return LyricsFormatters.sanitizeMonotonic(
            doc.copy(lines = timedLines, overallConfidence = 100f, engineInfo = "Stage1-EvenTiming-PoC")
        )
    }

    private fun isLatinOrDigit(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch.code in 0x00C0..0x024F

    private fun isKana(ch: Char): Boolean {
        val code = ch.code
        return code in 0x3040..0x309F || code in 0x30A0..0x30FF
    }
}

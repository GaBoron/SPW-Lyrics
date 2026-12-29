package dev.gaboron.spwlyrics.domain

/** Parsed quality signals derived strictly from lyric content, never provider hints. */
data class LyricsQualityProfile(
    val quality: LyricsQuality,
    val hasRealLyrics: Boolean,
    val timelineHealthy: Boolean,
    val bodyComplete: Boolean,
    val spanHealthy: Boolean,
    val timingCoverageBucket: Int,
    val endTimingCoverageBucket: Int,
    val anomalyBucket: Int,
    val structuralRichness: Int,
    val secondaryRichness: Int,
    val secondaryCoverageBucket: Int,
    val hasBackgroundVocals: Boolean,
    val hasDuet: Boolean,
    val hasRuby: Boolean,
    val hasTranslation: Boolean,
    val hasRomanization: Boolean,
    val needsTranslation: Boolean,
    val needsRomanization: Boolean,
    val timingAnomalyCount: Int,
    val timingCoverage: Double,
    val endTimingCoverage: Double,
    val lineCount: Int,
    val charCount: Int,
    val spanRatio: Double?,
) {
    val secondarySatisfied: Boolean
        get() = (!needsTranslation || hasTranslation) && (!needsRomanization || hasRomanization)

    val isSufficientlyGood: Boolean
        get() = hasRealLyrics &&
            quality == LyricsQuality.KARAOKE_SYNCED &&
            timelineHealthy &&
            bodyComplete &&
            spanHealthy &&
            timingAnomalyCount == 0 &&
            timingCoverage >= 0.95 &&
            endTimingCoverage >= 0.90 &&
            secondarySatisfied

    val isAbsoluteCeiling: Boolean
        get() = isSufficientlyGood &&
            timingCoverageBucket == 20 &&
            endTimingCoverageBucket == 10 &&
            structuralRichness == 3 &&
            secondaryRichness == 2 &&
            secondaryCoverageBucket == 4
}

/** Combined candidate ranking key: parsed lyric quality, then match confidence, then source reliability. */
data class RankedLyric(
    val profile: LyricsQualityProfile,
    val matchScore: Double,
    val sameRecording: Boolean,
    val source: LyricsSource,
)

/**
 * Ranks same-recording lyric candidates using actual parsed quality first.
 * Internal source priority is strictly the final tie-breaker so a fixed source never overrides quality.
 */
object LyricsQualityRanking {
    private const val DURATION_OVERRUN_TOLERANCE_MS = 15_000L
    private const val MIN_COMPLETE_DURATION_MS = 60_000L
    private const val MIN_COMPLETE_LINES = 4
    private const val MIN_COMPLETE_CHARS = 20
    private const val MIN_COMPLETE_SPAN_RATIO = 0.30
    private const val HEALTHY_SPAN_RATIO = 0.55
    private const val MAX_HEALTHY_ANOMALY_RATE = 0.10
    private const val WORD_BOUNDARY_TOLERANCE_MS = 500L

    private val RUBY_ROLE_REGEX = Regex("""(?i)(?:^|[\s:])role\s*=\s*["']x-rt(?:-(?:before|after))?["'][^>]*>\s*[^\s<]""")

    /**
     * Dispatch order for progressive search under limited concurrency.
     * Prefers low-latency, high-hit-rate sources ahead of slower supplemental catalogs.
     */
    private val SEARCH_DISPATCH_ORDER = listOf(
        LyricsSource.AMLL,
        LyricsSource.QQ,
        LyricsSource.KUGOU,
        LyricsSource.NETEASE,
        LyricsSource.LUNABEAT,
        LyricsSource.UNISON,
        LyricsSource.LRCLIB,
        LyricsSource.SODA,
        LyricsSource.KUWO,
        LyricsSource.APPLE,
        LyricsSource.PETITLYRICS,
        LyricsSource.LRCSHARE,
        LyricsSource.MUSICBRAINZ,
        LyricsSource.LOCAL,
    )

    fun searchPriority(source: LyricsSource): Int =
        SEARCH_DISPATCH_ORDER.indexOf(source).takeIf { it >= 0 } ?: Int.MAX_VALUE

    fun profile(document: LyricsDocument, trackDurationMs: Long? = null): LyricsQualityProfile {
        val primary = document.lines.filter { !it.background && !it.sourceCredit && it.text.isNotBlank() }
        val hasRealLyrics = primary.isNotEmpty() && !document.isInstrumental
        val parsedQuality = document.quality
        val lineCount = primary.size
        val charCount = primary.sumOf { line -> line.text.count { !it.isWhitespace() } }
        val timedPrimary = primary.filter { it.startMs != null }
        val validDuration = trackDurationMs?.takeIf { it > 0L }

        var anomalyCount = 0
        var hasSevereAnomaly = false
        var previousStart: Long? = null
        var totalWords = 0
        var positiveDurationWords = 0
        var validKaraokeLines = 0
        var validLineTimedLines = 0
        var validEndLines = 0

        for (line in primary) {
            val start = line.startMs
            val end = line.effectiveEndMs()
            if (start != null) {
                if (start < 0L) {
                    anomalyCount++
                    hasSevereAnomaly = true
                } else {
                    validLineTimedLines++
                }
                if (previousStart != null && start < previousStart) {
                    anomalyCount++
                    hasSevereAnomaly = true
                }
                previousStart = maxOf(previousStart ?: start, start)
                if (validDuration != null && start > validDuration + DURATION_OVERRUN_TOLERANCE_MS) {
                    anomalyCount++
                    hasSevereAnomaly = true
                }
            }
            if (end != null) {
                if (end < 0L) {
                    anomalyCount++
                    hasSevereAnomaly = true
                } else if (start != null && end < start) {
                    anomalyCount++
                    hasSevereAnomaly = true
                } else if (start != null && end > start) {
                    validEndLines++
                }
                if (validDuration != null && end > validDuration + DURATION_OVERRUN_TOLERANCE_MS) {
                    anomalyCount++
                    hasSevereAnomaly = true
                }
            }
            if (line.words.isNotEmpty()) {
                val wordsValid = LyricsGranularityClassifier.hasValidWordTiming(line)
                val negativeWord = line.words.any { it.startMs < 0L || it.endMs < 0L }
                val overrunWord = validDuration != null &&
                    line.words.any { it.endMs > validDuration + DURATION_OVERRUN_TOLERANCE_MS }
                val outsideLine = line.words.any {
                    (start != null && it.startMs < start - WORD_BOUNDARY_TOLERANCE_MS) ||
                        (end != null && it.endMs > end + WORD_BOUNDARY_TOLERANCE_MS)
                }
                if (!wordsValid || negativeWord || overrunWord || outsideLine) {
                    anomalyCount++
                    if (negativeWord || overrunWord) hasSevereAnomaly = true
                }
                for (word in line.words) {
                    totalWords++
                    if (word.endMs > word.startMs) positiveDurationWords++
                }
                if (start != null && wordsValid && !negativeWord && !overrunWord && !outsideLine &&
                    coversLineText(line)
                ) {
                    validKaraokeLines++
                }
            }
        }

        val degenerateKaraoke = parsedQuality == LyricsQuality.KARAOKE_SYNCED &&
            totalWords >= 4 && positiveDurationWords * 2 < totalWords
        if (degenerateKaraoke) {
            anomalyCount++
            hasSevereAnomaly = true
        }

        // A single span wrapping an entire sentence supplies only line-level timing.
        val quality = if (parsedQuality == LyricsQuality.KARAOKE_SYNCED &&
            validKaraokeLines * 5 < lineCount * 4
        ) LyricsQuality.LINE_SYNCED else parsedQuality
        val timingCoverage = when {
            lineCount == 0 || quality == LyricsQuality.PLAIN -> 0.0
            quality == LyricsQuality.KARAOKE_SYNCED -> validKaraokeLines.toDouble() / lineCount
            else -> validLineTimedLines.toDouble() / lineCount
        }.coerceIn(0.0, 1.0)

        val endTimingCoverage = when {
            timedPrimary.isEmpty() || quality == LyricsQuality.PLAIN -> 0.0
            else -> validEndLines.toDouble() / timedPrimary.size
        }.coerceIn(0.0, 1.0)

        val spanRatio = if (validDuration != null && timedPrimary.isNotEmpty()) {
            val firstStart = timedPrimary.minOf { it.startMs!! }.coerceAtLeast(0L)
            val lastEnd = timedPrimary.maxOf { (it.effectiveEndMs() ?: it.startMs!!).coerceAtLeast(firstStart) }
            ((lastEnd - firstStart).toDouble() / validDuration).coerceIn(0.0, 1.2)
        } else {
            null
        }

        val anomalyRate = if (lineCount == 0) 0.0 else anomalyCount.toDouble() / lineCount
        val collapsed = timedPrimary.size >= 4 && timedPrimary.distinctBy { it.startMs }.size == 1
        val timelineHealthy = !hasSevereAnomaly && !collapsed && anomalyRate <= MAX_HEALTHY_ANOMALY_RATE &&
            (quality == LyricsQuality.PLAIN || validLineTimedLines * 5 >= lineCount * 4)
        val bodyComplete = if (validDuration != null && validDuration >= MIN_COMPLETE_DURATION_MS) {
            lineCount >= MIN_COMPLETE_LINES && charCount >= MIN_COMPLETE_CHARS &&
                (spanRatio == null || spanRatio >= MIN_COMPLETE_SPAN_RATIO)
        } else {
            lineCount >= 1 && charCount >= 1
        }
        val spanHealthy = spanRatio == null || spanRatio >= HEALTHY_SPAN_RATIO

        // Ignore isolated markup on long documents and empty or copied secondary rows.
        val voiceThreshold = maxOf(1, (lineCount + 9) / 10)
        val hasBackgroundVocals = document.lines.count {
            it.background && !it.sourceCredit && it.text.isNotBlank() && it.startMs != null
        } >= voiceThreshold
        val hasDuet = primary.mapNotNull { it.agent?.trim()?.takeIf(String::isNotEmpty) }
            .groupingBy { it }.eachCount().values.count { it >= voiceThreshold } >= 2
        val hasRuby = (document.rawTtml?.let { RUBY_ROLE_REGEX.findAll(it).take(voiceThreshold).count() } ?: 0) >= voiceThreshold
        val structuralRichness = listOf(hasBackgroundVocals, hasDuet, hasRuby).count { it }

        val secondaryThreshold = maxOf(1, (lineCount + 1) / 2)
        fun meaningful(row: String?, original: String) =
            row != null && row.any(Char::isLetterOrDigit) && !row.trim().equals(original.trim(), true)
        val translationCount = primary.count { meaningful(it.translation, it.text) }
        val romanizationCount = primary.count {
            meaningful(it.romanization, it.text) && !it.romanization?.trim().equals(it.translation?.trim(), true)
        }
        val hasTranslation = translationCount >= secondaryThreshold
        val hasRomanization = romanizationCount >= secondaryThreshold
        val secondaryRichness = (if (hasTranslation) 1 else 0) + (if (hasRomanization) 1 else 0)
        val secondaryCoverage = if (lineCount == 0 || secondaryRichness == 0) 0.0 else {
            val sum = (if (hasTranslation) translationCount.toDouble() / lineCount else 0.0) +
                (if (hasRomanization) romanizationCount.toDouble() / lineCount else 0.0)
            (sum / secondaryRichness).coerceIn(0.0, 1.0)
        }

        val (needsTranslation, needsRomanization) = scriptNeeds(primary)

        return LyricsQualityProfile(
            quality = quality,
            hasRealLyrics = hasRealLyrics,
            timelineHealthy = timelineHealthy,
            bodyComplete = bodyComplete,
            spanHealthy = spanHealthy,
            timingCoverageBucket = (timingCoverage * 20).toInt().coerceIn(0, 20),
            endTimingCoverageBucket = (endTimingCoverage * 10).toInt().coerceIn(0, 10),
            anomalyBucket = when {
                anomalyCount == 0 -> 0
                anomalyRate <= 0.05 -> 1
                anomalyRate <= MAX_HEALTHY_ANOMALY_RATE -> 2
                else -> 3
            },
            structuralRichness = structuralRichness,
            secondaryRichness = secondaryRichness,
            secondaryCoverageBucket = (secondaryCoverage * 4).toInt().coerceIn(0, 4),
            hasBackgroundVocals = hasBackgroundVocals,
            hasDuet = hasDuet,
            hasRuby = hasRuby,
            hasTranslation = hasTranslation,
            hasRomanization = hasRomanization,
            needsTranslation = needsTranslation,
            needsRomanization = needsRomanization,
            timingAnomalyCount = anomalyCount,
            timingCoverage = timingCoverage,
            endTimingCoverage = endTimingCoverage,
            lineCount = lineCount,
            charCount = charCount,
            spanRatio = spanRatio,
        )
    }

    /** Returns negative if [left] is better than [right]. */
    fun compareQuality(left: LyricsQualityProfile, right: LyricsQualityProfile): Int {
        compareValues(right.hasRealLyrics, left.hasRealLyrics).takeIf { it != 0 }?.let { return it }
        // Gate out severely broken timelines and clearly truncated bodies before comparing granularity.
        compareValues(right.timelineHealthy, left.timelineHealthy).takeIf { it != 0 }?.let { return it }
        compareValues(right.bodyComplete, left.bodyComplete).takeIf { it != 0 }?.let { return it }
        compareValues(right.spanHealthy, left.spanHealthy).takeIf { it != 0 }?.let { return it }
        compareValues(left.anomalyBucket, right.anomalyBucket).takeIf { it != 0 }?.let { return it }
        compareValues(right.quality.rank, left.quality.rank).takeIf { it != 0 }?.let { return it }
        compareValues(right.timingCoverageBucket, left.timingCoverageBucket).takeIf { it != 0 }?.let { return it }
        compareValues(right.endTimingCoverageBucket, left.endTimingCoverageBucket).takeIf { it != 0 }?.let { return it }
        compareValues(right.hasTranslation, left.hasTranslation).takeIf { it != 0 }?.let { return it }
        compareValues(right.secondaryRichness, left.secondaryRichness).takeIf { it != 0 }?.let { return it }
        compareValues(right.secondaryCoverageBucket, left.secondaryCoverageBucket).takeIf { it != 0 }?.let { return it }
        return compareValues(right.structuralRichness, left.structuralRichness)
    }

    /** Returns negative if [left] ranks ahead of [right]. */
    fun compare(left: RankedLyric, right: RankedLyric): Int {
        compareQuality(left.profile, right.profile).takeIf { it != 0 }?.let { return it }
        compareValues(right.sameRecording, left.sameRecording).takeIf { it != 0 }?.let { return it }
        // Bucket near-exact metadata together so reissue details do not override source preference.
        compareValues(right.matchScore.coerceAtMost(0.95), left.matchScore.coerceAtMost(0.95))
            .takeIf { it != 0 }?.let { return it }
        return compareValues(left.source.priority, right.source.priority)
    }

    private fun coversLineText(line: LyricLine): Boolean {
        val text = line.text.filter(Char::isLetterOrDigit)
        val words = line.words.filter { it.endMs > it.startMs && it.text.any(Char::isLetterOrDigit) }
        if (text.isEmpty() || words.isEmpty()) return false
        if (text.length > 1 && words.first().startMs == words.last().startMs) return false
        val sung = words.joinToString("") { it.text }.filter(Char::isLetterOrDigit)
        return sung.length * 10 >= text.length * 8 && text.contains(sung, ignoreCase = true)
    }

    private fun scriptNeeds(lines: List<LyricLine>): Pair<Boolean, Boolean> {
        var han = 0
        var kanaOrHangul = 0
        var latin = 0
        for (line in lines) {
            for (ch in line.text) {
                when {
                    ch in '\u3040'..'\u30FF' || ch in '\u31F0'..'\u31FF' ||
                        ch in '\uAC00'..'\uD7AF' || ch in '\u1100'..'\u11FF' ||
                        ch in '\u3130'..'\u318F' -> kanaOrHangul++
                    Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN -> han++
                    ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
                }
            }
        }
        val total = han + kanaOrHangul + latin
        if (total == 0) return false to false
        if (kanaOrHangul >= 3 && kanaOrHangul * 10 >= total) return true to true
        if (latin * 2 > total && han * 4 < total) return true to false
        return false to false
    }
}

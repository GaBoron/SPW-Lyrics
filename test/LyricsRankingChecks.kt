package dev.gaboron.spwlyrics.regression

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import dev.gaboron.spwlyrics.application.LyricsResolver
import dev.gaboron.spwlyrics.application.LyricsSelectionPolicy
import dev.gaboron.spwlyrics.application.ResolvedLyrics
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsPreferences
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsQualityRanking
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.RankedLyric
import dev.gaboron.spwlyrics.domain.RecordingConfidence
import dev.gaboron.spwlyrics.domain.TextNormalizer
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.PluginSettings
import dev.gaboron.spwlyrics.provider.LyricsProvider
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer

internal object LyricsRankingChecks {
    fun run() {
        matchingSimilarity()
        hardRecordingGate()
        qualityRankingOverridesSourcePriority()
        progressiveDispatchAndEarlyCancellation()
        independentSourceSwitches()
    }

    private fun matchingSimilarity() {
        check(TextNormalizer.titleSimilarity("Nightfall (夜幕)", "夜幕") == 1.0)
        check(TextNormalizer.titleSimilarity("(Live)", "!!!") == 0.0)
        check(TextNormalizer.titleSimilarity("kitten", "sitting") == (1.0 - 3.0 / 7) * 0.75)
        check(TextNormalizer.titleSimilarity("sitting", "kitten") == (1.0 - 3.0 / 7) * 0.75)

        val query = TrackQuery("Nightfall", listOf("Alice", "A lice", "Bob"), "")
        val candidate = LyricsCandidate(LyricsSource.QQ, "1", "Nightfall", listOf("Alice", "Bobb", "Bobb"))
        // Local duplicates count once, remote credits keep their original weight.
        val bob = 0.78 + 0.22 * 3 / 4
        val local = (1.0 + bob) / 2
        val remote = (1.0 + bob + bob) / 3
        check(MatchEngine.score(query, candidate).artistScore == remote * 0.35 + local * 0.65)
    }

    private fun hardRecordingGate() {
        // Word boundaries prevent false version conflicts inside normal English words.
        check(TextNormalizer.versionTokens("Alive").isEmpty())
        check(TextNormalizer.versionTokens("Discover").isEmpty())
        check(TextNormalizer.versionTokens("Instrument").isEmpty())
        check(TextNormalizer.versionTokens("Song (Live)") == TextNormalizer.versionTokens("Song（现场版）"))
        check(TextNormalizer.versionTokens("Song (伴奏)") == TextNormalizer.versionTokens("Song [Instrumental]"))
        check(TextNormalizer.versionTokens("Song (翻唱)") == TextNormalizer.versionTokens("Song (Cover)"))
        check(TextNormalizer.versionTokens("Song (Demo)") != TextNormalizer.versionTokens("Song"))

        val query = TrackQuery(
            title = "Nightfall",
            artists = listOf("Alice"),
            album = "Horizon",
            durationMs = 200_000L,
            externalIds = mapOf("isrc" to "USAAA2600001", "ncmMusicId" to "10001"),
        )
        val base = LyricsCandidate(
            source = LyricsSource.NETEASE,
            remoteId = "10001",
            title = "Nightfall",
            artists = listOf("Alice"),
            album = "Horizon",
            durationMs = 200_000L,
        )

        fun accepts(candidate: LyricsCandidate) = MatchEngine.decide(query, listOf(candidate)).winner != null

        // Matching ISRC passes even with localized artist credit.
        val localizedIsrc = base.copy(
            source = LyricsSource.APPLE,
            artists = listOf("爱丽丝"),
            externalIds = mapOf("isrc" to "us-aaa-26-00001"),
        )
        check(MatchEngine.score(query, localizedIsrc).isrcMatch)
        check(accepts(localizedIsrc))

        // Conflicting ISRC is hard-rejected even when metadata matches identically.
        val wrongIsrc = base.copy(externalIds = mapOf("isrc" to "USBBB2699999"))
        check(MatchEngine.score(query, wrongIsrc).isrcConflict)
        check(!accepts(wrongIsrc))

        // Same-platform ID mismatch is hard-rejected.
        val wrongNeteaseId = base.copy(externalIds = mapOf("ncmMusicId" to "99999"))
        check(MatchEngine.score(query, wrongNeteaseId).platformIdConflict)
        check(!accepts(wrongNeteaseId))

        // Cross-platform ID mismatch on an aggregate AMLL record does not block a matching recording.
        val aggregateAmll = base.copy(
            source = LyricsSource.AMLL,
            externalIds = mapOf("ncmMusicId" to "99999"),
        )
        check(!MatchEngine.score(query, aggregateAmll).platformIdConflict)
        check(accepts(aggregateAmll))

        // Version and severe duration conflicts reject even when ISRC matches.
        check(!accepts(localizedIsrc.copy(title = "Nightfall (Live)")))
        check(!accepts(localizedIsrc.copy(title = "Nightfall (伴奏)")))
        check(!accepts(localizedIsrc.copy(durationMs = 212_000L)))

        // A similar title and partial artist credit alone cannot establish an AMLL match.
        val borderlineQuery = TrackQuery("Rainy Days", listOf("First Singer"), "Album", durationMs = 180_000L)
        val borderlineAmll = LyricsCandidate(
            source = LyricsSource.AMLL,
            remoteId = "border",
            title = "Rainy Dayz!",
            artists = listOf("First"),
            album = "Other",
            durationMs = 180_000L,
        )
        check(MatchEngine.decide(borderlineQuery, listOf(borderlineAmll)).winner == null)

        check(MatchEngine.score(query, base.copy(title = "Moon")).confidence == RecordingConfidence.POSSIBLE)
        check(MatchEngine.score(query, base.copy(artists = listOf("Bob"))).confidence == RecordingConfidence.CONFLICT)
        val reissue = base.copy(remoteId = "new", album = "Singles", durationMs = null)
        val releases = MatchEngine.decide(query, listOf(base, reissue))
        check(!releases.ambiguous && MatchEngine.alternatives(releases).size == 2)
        check(!accepts(reissue.copy(title = "Nightfall (混音版)")))
        check(!accepts(reissue.copy(album = "Live in Tokyo")))
        check(!accepts(reissue.copy(title = "Nightfall (Cover)")))
        check(!MatchEngine.score(query.copy(title = "Nightfall (A Remix)"),
            reissue.copy(title = "Nightfall (B Remix)")).passesAutomaticGate)

        // Rejected same-recording candidates (version or duration conflict) must never block valid ones.
        val badSameRecordingLive = localizedIsrc.copy(remoteId = "bad-live", title = "Nightfall (Live)")
        val badSameRecordingDuration = localizedIsrc.copy(remoteId = "bad-dur", durationMs = 212_000L)
        val validFallback = base.copy(remoteId = "valid-meta", externalIds = emptyMap())
        val decisionAfterLive = MatchEngine.decide(
            query,
            listOf(badSameRecordingLive, validFallback),
        )
        check(decisionAfterLive.winner?.candidate?.remoteId == "valid-meta")
        check(decisionAfterLive.ranked.first().candidate.remoteId == "valid-meta")
        check(!decisionAfterLive.ambiguous)

        val decisionAfterDuration = MatchEngine.decide(
            query,
            listOf(badSameRecordingDuration, validFallback),
        )
        check(decisionAfterDuration.winner?.candidate?.remoteId == "valid-meta")
        check(decisionAfterDuration.ranked.first().candidate.remoteId == "valid-meta")

        val allRejected = MatchEngine.decide(
            query,
            listOf(badSameRecordingLive, badSameRecordingDuration),
        )
        check(allRejected.winner == null)
    }

    private fun qualityRankingOverridesSourcePriority() {
        val duration = 180_000L

        fun wordLine(index: Int, start: Long, end: Long, text: String, translation: String? = null,
            romanization: String? = null, agent: String? = null): LyricLine {
            val mid = (start + end) / 2
            val first = text.take(text.length / 2).ifEmpty { text }
            val second = text.drop(first.length).ifEmpty { " " }
            val words = if (second == " ") listOf(LyricWord(start, end, first))
                else listOf(LyricWord(start, mid, first), LyricWord(mid, end, second))
            return LyricLine(start, end, text, words, translation, romanization, agent = agent)
        }

        fun karaokeDoc(
            source: LyricsSource,
            lineCount: Int = 8,
            translation: Boolean = false,
            romanization: Boolean = false,
            background: Boolean = false,
            duet: Boolean = false,
            ruby: Boolean = false,
        ): LyricsDocument {
            val step = 15_000L
            val lines = buildList {
                repeat(lineCount) { i ->
                    val start = 10_000L + i * step
                    val end = start + 10_000L
                    add(
                        wordLine(
                            i,
                            start,
                            end,
                            "星光照亮夜空的第${i}行",
                            translation = if (translation) "Line $i" else null,
                            romanization = if (romanization) "xing guang $i" else null,
                            agent = if (duet) (if (i % 2 == 0) "v1" else "v2") else "v1",
                        ),
                    )
                }
                if (background) {
                    add(LyricLine(12_000L, 14_000L, "和声", background = true))
                }
            }
            val ttml = if (ruby) """<tt><p><span ttm:role="x-rt">ほし</span>星</p></tt>""" else null
            return LyricsDocument(source, if (ruby) LyricsFormat.TTML else LyricsFormat.LRC, lines, rawTtml = ttml)
        }

        fun lineDoc(source: LyricsSource): LyricsDocument = LyricsDocument(
            source,
            LyricsFormat.LRC,
            (0 until 8).map { i -> LyricLine(10_000L + i * 15_000L, 20_000L + i * 15_000L, "逐行歌词第${i}行") },
        )

        fun rank(doc: LyricsDocument, matchScore: Double = 0.90, sameRecording: Boolean = false) = RankedLyric(
            LyricsQualityRanking.profile(doc, duration),
            matchScore,
            sameRecording,
            doc.source,
        )

        // Karaoke from lower-priority source beats line-synced from AMLL.
        check(LyricsQualityRanking.compare(rank(karaokeDoc(LyricsSource.LRCSHARE)), rank(lineDoc(LyricsSource.AMLL))) < 0)

        // Real lyrics beat instrumental notice regardless of source.
        val instrumental = LyricsDocument(LyricsSource.AMLL, LyricsFormat.PLAIN, listOf(LyricLine(text = "纯音乐，请欣赏")))
        val realPlain = LyricsDocument(LyricsSource.LRCSHARE, LyricsFormat.PLAIN, listOf(LyricLine(text = "真正的歌词内容")))
        check(LyricsQualityRanking.compare(rank(realPlain), rank(instrumental)) < 0)

        // Healthy timeline beats negative or out-of-order timeline.
        val healthy = karaokeDoc(LyricsSource.NETEASE)
        val negative = healthy.copy(source = LyricsSource.AMLL, lines = healthy.lines.mapIndexed { i, line ->
            if (i == 0) line.copy(startMs = -500L) else line
        })
        check(!LyricsQualityRanking.profile(negative, duration).timelineHealthy)
        check(LyricsQualityRanking.compare(rank(healthy), rank(negative)) < 0)

        val outOfOrder = healthy.copy(source = LyricsSource.AMLL, lines = healthy.lines.reversed())
        check(!LyricsQualityRanking.profile(outOfOrder, duration).timelineHealthy)
        check(LyricsQualityRanking.compare(rank(healthy), rank(outOfOrder)) < 0)

        // Complete body beats truncated 2-line karaoke from AMLL.
        val truncated = karaokeDoc(LyricsSource.AMLL, lineCount = 2)
        check(!LyricsQualityRanking.profile(truncated, duration).bodyComplete)
        check(LyricsQualityRanking.compare(rank(healthy), rank(truncated)) < 0)

        // Four-minute song: full line-synced beats truncated (~1 min) or severely broken karaoke.
        val fourMin = 240_000L
        fun rankFourMin(doc: LyricsDocument) = RankedLyric(LyricsQualityRanking.profile(doc, fourMin), 0.90, false, doc.source)
        val truncatedOneMinKaraoke = LyricsDocument(
            LyricsSource.AMLL,
            LyricsFormat.TTML,
            (0 until 6).map { i ->
                val start = 5_000L + i * 10_000L
                wordLine(i, start, start + 8_000L, "前两段逐字歌词第${i}行")
            },
        )
        val fullLineSynced = LyricsDocument(
            LyricsSource.QQ,
            LyricsFormat.LRC,
            (0 until 12).map { i ->
                val start = 5_000L + i * 19_000L
                LyricLine(start, start + 15_000L, "整首逐行歌词第${i}行")
            },
        )
        check(!LyricsQualityRanking.profile(truncatedOneMinKaraoke, fourMin).bodyComplete)
        check(LyricsQualityRanking.profile(fullLineSynced, fourMin).bodyComplete)
        check(LyricsQualityRanking.compare(rankFourMin(fullLineSynced), rankFourMin(truncatedOneMinKaraoke)) < 0)

        val brokenKaraoke = fullLineSynced.copy(
            source = LyricsSource.AMLL,
            lines = fullLineSynced.lines.mapIndexed { i, line ->
                val s = if (i == 0) -1_000L else line.startMs!!
                val e = line.endMs!!
                wordLine(i, s, e, line.text)
            },
        )
        check(!LyricsQualityRanking.profile(brokenKaraoke, fourMin).timelineHealthy)
        check(LyricsQualityRanking.compare(rankFourMin(fullLineSynced), rankFourMin(brokenKaraoke)) < 0)

        // Normal long intro (90s) + long outro (70s) with 80s vocal span (33.3%) remains complete.
        val longIntroOutroLines = (0 until 8).map { i ->
            val start = 90_000L + i * 10_000L
            wordLine(i, start, start + 9_000L, "长前奏尾奏歌词第${i}行")
        }
        val longIntroOutroKaraoke = LyricsDocument(LyricsSource.QQ, LyricsFormat.LRC, longIntroOutroLines)
        val longIntroOutroLine = LyricsDocument(
            LyricsSource.AMLL,
            LyricsFormat.LRC,
            longIntroOutroLines.map { it.copy(words = emptyList()) },
        )
        check(LyricsQualityRanking.profile(longIntroOutroKaraoke, fourMin).bodyComplete)
        check(LyricsQualityRanking.compare(rankFourMin(longIntroOutroKaraoke), rankFourMin(longIntroOutroLine)) < 0)

        // Normal long instrumental interlude (2-min gap) remains complete and span-healthy.
        val interludeLines = (0 until 4).map { i ->
            val start = 15_000L + i * 8_000L
            wordLine(i, start, start + 7_000L, "间奏前歌词第${i}行")
        } + (0 until 4).map { i ->
            val start = 170_000L + i * 12_000L
            wordLine(i + 4, start, start + 10_000L, "间奏后歌词第${i}行")
        }
        val interludeKaraoke = LyricsDocument(LyricsSource.QQ, LyricsFormat.LRC, interludeLines)
        val interludeLine = LyricsDocument(
            LyricsSource.AMLL,
            LyricsFormat.LRC,
            interludeLines.map { it.copy(words = emptyList()) },
        )
        val interludeProfile = LyricsQualityRanking.profile(interludeKaraoke, fourMin)
        check(interludeProfile.bodyComplete && interludeProfile.spanHealthy)
        check(LyricsQualityRanking.compare(rankFourMin(interludeKaraoke), rankFourMin(interludeLine)) < 0)

        // When both candidates share an ultra-short span (<30%), karaoke still beats line-synced.
        val ultraIntroKaraoke = LyricsDocument(
            LyricsSource.QQ,
            LyricsFormat.LRC,
            (0 until 6).map { i ->
                val start = 150_000L + i * 8_000L
                wordLine(i, start, start + 7_000L, "超长前奏歌词第${i}行")
            },
        )
        val ultraIntroLine = ultraIntroKaraoke.copy(
            source = LyricsSource.AMLL,
            lines = ultraIntroKaraoke.lines.map { it.copy(words = emptyList()) },
        )
        check(LyricsQualityRanking.compare(rankFourMin(ultraIntroKaraoke), rankFourMin(ultraIntroLine)) < 0)

        // Collapsed zero-duration karaoke words are treated as unhealthy timing.
        val degenerate = healthy.copy(
            source = LyricsSource.AMLL,
            lines = healthy.lines.map { line ->
                line.copy(words = line.words.map { w -> w.copy(endMs = w.startMs) })
            },
        )
        check(!LyricsQualityRanking.profile(degenerate, duration).timelineHealthy)
        check(LyricsQualityRanking.compare(rank(healthy), rank(degenerate)) < 0)

        // Rich annotations (background + duet + ruby) beat plain karaoke from higher-priority source.
        val richStruct = karaokeDoc(LyricsSource.NETEASE, background = true, duet = true, ruby = true)
        check(LyricsQualityRanking.compare(rank(richStruct), rank(karaokeDoc(LyricsSource.AMLL))) < 0)

        // Translation + romanization beat plain karaoke from AMLL.
        val withSecondary = karaokeDoc(LyricsSource.QQ, translation = true, romanization = true)
        check(LyricsQualityRanking.compare(rank(withSecondary), rank(karaokeDoc(LyricsSource.AMLL))) < 0)

        // One stray translated line on an 8-line song does not qualify as having translation.
        val strayTranslation = healthy.copy(
            source = LyricsSource.NETEASE,
            lines = healthy.lines.mapIndexed { i, line ->
                if (i == 0) line.copy(translation = "only one") else line
            },
        )
        check(!LyricsQualityRanking.profile(strayTranslation, duration).hasTranslation)

        val copied = healthy.copy(lines = healthy.lines.map { it.copy(translation = it.text) })
        check(!rank(copied).profile.hasTranslation)
        val sparse = richStruct.copy(lines = richStruct.lines.mapIndexed { i, line ->
            if (i < 4) line.copy(startMs = null, endMs = null, words = emptyList()) else line
        })
        check(LyricsQualityRanking.compare(rank(lineDoc(LyricsSource.QQ)), rank(sparse)) < 0)
        val wrapped = healthy.copy(lines = healthy.lines.map {
            it.copy(words = listOf(LyricWord(it.startMs!!, it.endMs!!, it.text)))
        })
        check(rank(wrapped).profile.quality == LyricsQuality.LINE_SYNCED)
        check(LyricsQualityRanking.compare(rank(withSecondary), rank(richStruct)) < 0)
        check(!LyricsSelectionPolicy.canReplace(rank(healthy).profile, rank(healthy.copy(source = LyricsSource.AMLL)).profile))

        // Equal quality breaks ties by exact recording ID, then match score, then internal source priority.
        val qqExact = rank(karaokeDoc(LyricsSource.QQ), matchScore = 0.88, sameRecording = true)
        val amllMeta = rank(karaokeDoc(LyricsSource.AMLL), matchScore = 0.99, sameRecording = false)
        check(LyricsQualityRanking.compare(qqExact, amllMeta) < 0)

        val kugouHigherScore = rank(karaokeDoc(LyricsSource.KUGOU), matchScore = 0.97)
        val amllLowerScore = rank(karaokeDoc(LyricsSource.AMLL), matchScore = 0.88)
        check(LyricsQualityRanking.compare(kugouHigherScore, amllLowerScore) < 0)

        check(LyricsQualityRanking.compare(rank(karaokeDoc(LyricsSource.AMLL)), rank(karaokeDoc(LyricsSource.QQ))) < 0)
        check(LyricsQualityRanking.compare(rank(karaokeDoc(LyricsSource.QQ)), rank(karaokeDoc(LyricsSource.NETEASE))) < 0)

        val expectedDisplayOrder = listOf(
            LyricsSource.AMLL,
            LyricsSource.QQ,
            LyricsSource.LRCLIB,
            LyricsSource.LUNABEAT,
            LyricsSource.KUGOU,
            LyricsSource.UNISON,
            LyricsSource.NETEASE,
            LyricsSource.SODA,
            LyricsSource.KUWO,
            LyricsSource.APPLE,
            LyricsSource.PETITLYRICS,
            LyricsSource.LRCSHARE,
        )
        check(LyricsSource.entries.filter { it.hasLyrics && it != LyricsSource.LOCAL } == expectedDisplayOrder) {
            "Unexpected lyric source display order: ${LyricsSource.entries.filter { it.hasLyrics && it != LyricsSource.LOCAL }}"
        }

        val expectedTieBreakOrder = listOf(
            LyricsSource.AMLL,
            LyricsSource.LUNABEAT,
            LyricsSource.UNISON,
            LyricsSource.APPLE,
            LyricsSource.QQ,
            LyricsSource.SODA,
            LyricsSource.KUGOU,
            LyricsSource.NETEASE,
            LyricsSource.KUWO,
            LyricsSource.PETITLYRICS,
            LyricsSource.LRCLIB,
            LyricsSource.LRCSHARE,
        )
        expectedTieBreakOrder.zipWithNext().forEach { (higher, lower) ->
            check(LyricsQualityRanking.compare(rank(karaokeDoc(higher)), rank(karaokeDoc(lower))) < 0) {
                "Expected $higher to beat $lower on equal quality and confidence"
            }
        }

        // Complete word-synced LRCLIB lyrics beat line-synced lyrics from higher tie-break sources.
        check(LyricsQualityRanking.compare(rank(karaokeDoc(LyricsSource.LRCLIB)), rank(lineDoc(LyricsSource.AMLL))) < 0)
        check(LyricsQualityRanking.compare(rank(karaokeDoc(LyricsSource.LRCLIB)), rank(lineDoc(LyricsSource.LUNABEAT))) < 0)
        check(LyricsQualityRanking.compare(rank(karaokeDoc(LyricsSource.LRCLIB)), rank(lineDoc(LyricsSource.QQ))) < 0)
    }

    private fun progressiveDispatchAndEarlyCancellation() {
        val query = TrackQuery("夜空星光", listOf("歌手甲"), "专辑", durationMs = 180_000L,
            externalIds = mapOf("serviceId" to "id-1"))
        val launched = CopyOnWriteArrayList<LyricsSource>()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val snapshots = CopyOnWriteArrayList<ResolvedLyrics>()

        val completeChineseKaraoke = LyricsDocument(
            LyricsSource.AMLL,
            LyricsFormat.TTML,
            (0 until 8).map { i ->
                val start = 10_000L + i * 15_000L
                val end = start + 10_000L
                val mid = (start + end) / 2
                LyricLine(
                    start, end, "夜空星光第${i}行",
                    words = listOf(LyricWord(start, mid, "夜空星"), LyricWord(mid, end, "光第${i}行")),
                    background = false,
                )
            } + LyricLine(12_000L, 14_000L, "和声", background = true),
        )
        check(LyricsQualityRanking.profile(completeChineseKaraoke, query.durationMs).isSufficientlyGood)

        // Dispatch order launches fast sources first and cancels queued slow sources on early stop.
        val releaseSlow = CountDownLatch(1)
        fun fakeProvider(source: LyricsSource, delayMs: Long, doc: LyricsDocument?): LyricsProvider = object : LyricsProvider {
            override val source = source
            override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> {
                launched += source
                val active = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(active, ::maxOf)
                try {
                    if (delayMs > 0) releaseSlow.await(delayMs, TimeUnit.MILLISECONDS)
                    return if (doc == null) emptyList() else listOf(
                        LyricsCandidate(source, "${source.name}-1", query.title, query.artists, query.album,
                            query.durationMs, externalIds = if (source == LyricsSource.AMLL) query.externalIds else emptyMap()),
                    )
                } finally {
                    inFlight.decrementAndGet()
                }
            }
            override fun fetch(candidate: LyricsCandidate) = doc
        }

        val providers = listOf(
            fakeProvider(LyricsSource.LRCSHARE, 500, completeChineseKaraoke.copy(source = LyricsSource.LRCSHARE)),
            fakeProvider(LyricsSource.APPLE, 500, completeChineseKaraoke.copy(source = LyricsSource.APPLE)),
            fakeProvider(LyricsSource.SODA, 500, completeChineseKaraoke.copy(source = LyricsSource.SODA)),
            fakeProvider(LyricsSource.NETEASE, 500, null),
            fakeProvider(LyricsSource.KUGOU, 500, null),
            fakeProvider(LyricsSource.QQ, 500, null),
            fakeProvider(LyricsSource.AMLL, 0, completeChineseKaraoke),
        )

        LyricsResolver(providers).use { resolver ->
            val result = resolver.resolveAutomaticProgressively(
                query = query,
                snapshotDeadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2),
            ) { snapshots += it }
            releaseSlow.countDown()
            check(result?.document?.source == LyricsSource.AMLL)
            check(maxInFlight.get() <= 4) { "Expected bounded foreground concurrency <= 4, got ${maxInFlight.get()}" }
            check(LyricsSource.LRCSHARE !in launched) { "Slow queued LRCSHARE should be cancelled before launch: $launched" }
            check(LyricsSource.APPLE !in launched) { "Slow queued APPLE should be cancelled before launch: $launched" }
            check(LyricsSource.SODA !in launched) { "Slow queued SODA should be cancelled before launch: $launched" }
        }

        // The first usable body must arrive before this same provider finishes its second fetch.
        val firstShown = CountDownLatch(1)
        val fetched = CopyOnWriteArrayList<String>()
        val multi = object : LyricsProvider {
            override val source = LyricsSource.AMLL
            override fun search(query: TrackQuery, keywords: String, limit: Int) =
                listOf("1", "2", "3", "4", "5").map { id ->
                    LyricsCandidate(source, id, query.title, query.artists, "Release $id",
                        externalIds = if (id == "1") query.externalIds else emptyMap())
                }
            override fun fetch(candidate: LyricsCandidate): LyricsDocument? {
                fetched += candidate.remoteId
                if (candidate.remoteId == "1") return completeChineseKaraoke.copy(
                    lines = completeChineseKaraoke.lines.map { it.copy(words = emptyList()) })
                check(firstShown.await(3, TimeUnit.SECONDS))
                return if (candidate.remoteId == "2") null else completeChineseKaraoke
            }
        }
        LyricsResolver(listOf(multi)).use { resolver ->
            val result = resolver.resolveAutomaticProgressively(query, Long.MAX_VALUE) {
                if (it.candidate.remoteId == "1") firstShown.countDown()
            }
            check(result?.candidate?.remoteId == "3")
            check(fetched == listOf("1", "2", "3"))
        }

        // Japanese lyrics missing translation & romanization must NOT trigger early stop.
        val japaneseNoSecondary = LyricsDocument(
            LyricsSource.AMLL,
            LyricsFormat.TTML,
            (0 until 8).map { i ->
                val start = 10_000L + i * 15_000L
                val end = start + 10_000L
                LyricLine(start, end, "夜空の星が光っている", listOf(LyricWord(start, end, "夜空の星が光っている")))
            },
        )
        val jpProfile = LyricsQualityRanking.profile(japaneseNoSecondary, query.durationMs)
        check(jpProfile.needsTranslation && jpProfile.needsRomanization)
        check(!jpProfile.isSufficientlyGood)
        check(LyricsSelectionPolicy.shouldUpgrade(jpProfile, LyricsPreferences.DEFAULT_ENABLED_SOURCES))
    }

    @OptIn(UnstableSpwWorkshopApi::class)
    private fun independentSourceSwitches() {
        val values = mutableMapOf<String, Boolean>(
            PluginSettings.sourceEnabledKey(LyricsSource.LRCSHARE) to false,
            PluginSettings.sourceEnabledKey(LyricsSource.SODA) to false,
        )
        val config = object : ConfigManager, ConfigHelper {
            lateinit var listener: Consumer<ConfigHelper>
            override fun getConfig() = this
            override fun getConfig(fileName: String) = this
            override fun addConfigChangeListener(listener: Consumer<ConfigHelper>) { this.listener = listener }
            override fun addConfigChangeListener(fileName: String, listener: Consumer<ConfigHelper>) { this.listener = listener }
            override fun removeConfigChangeListener(listener: Consumer<ConfigHelper>) = Unit
            override fun getConfigPath(): Path = Path.of("unused")
            override fun reload() = true
            override fun save() = true
            override fun set(key: String, value: Any) = Unit
            @Suppress("UNCHECKED_CAST")
            override fun <T> get(key: String, defaultValue: T): T = (values[key] ?: defaultValue) as T
        }
        PluginSettings(config).use { settings ->
            val prefs = settings.lyricsPreferences()
            val expectedDefaultLyrics = setOf(
                LyricsSource.AMLL,
                LyricsSource.QQ,
                LyricsSource.KUGOU,
                LyricsSource.NETEASE,
            )
            check(prefs.enabledSources == expectedDefaultLyrics) {
                "Expected default enabled sources to be only AMLL/QQ/KUGOU/NETEASE, got ${prefs.enabledSources}"
            }
            check(!prefs.isEnabled(LyricsSource.MUSICBRAINZ))
            check(!prefs.isEnabled(LyricsSource.LRCSHARE))
            check(!prefs.isEnabled(LyricsSource.SODA))
            check(!prefs.isEnabled(LyricsSource.LRCLIB))
            check(!prefs.isEnabled(LyricsSource.LUNABEAT))
            check(!prefs.isEnabled(LyricsSource.UNISON))
            check(!prefs.isEnabled(LyricsSource.KUWO))
            check(!prefs.isEnabled(LyricsSource.APPLE))
            check(!prefs.isEnabled(LyricsSource.PETITLYRICS))
            check(prefs.sources.take(4) == listOf(LyricsSource.AMLL, LyricsSource.QQ, LyricsSource.KUGOU, LyricsSource.NETEASE))
            check(prefs.key != LyricsPreferences(enabledSources = LyricsSource.entries.toSet() - LyricsSource.LOCAL).key)
        }

        // Disabled sources are excluded from automatic search and all-source manual search,
        // while still reachable when explicitly chosen in manual search.
        val called = CopyOnWriteArrayList<LyricsSource>()
        fun recordingProvider(source: LyricsSource) = object : LyricsProvider {
            override val source = source
            override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> {
                called += source
                return emptyList()
            }
            override fun fetch(candidate: LyricsCandidate) = null
        }
        val query = TrackQuery("Song", listOf("Singer"), "Album")
        LyricsResolver(
            listOf(recordingProvider(LyricsSource.AMLL), recordingProvider(LyricsSource.LRCSHARE)),
            preferences = { LyricsPreferences(enabledSources = setOf(LyricsSource.AMLL)) },
        ).use { resolver ->
            resolver.searchManual(query, "Song", source = null)
            check(called == listOf(LyricsSource.AMLL))
            called.clear()
            resolver.searchManual(query, "Song", source = LyricsSource.LRCSHARE)
            check(called == listOf(LyricsSource.LRCSHARE))
        }
    }
}

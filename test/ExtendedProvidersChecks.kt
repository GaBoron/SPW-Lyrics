package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.codec.KuwoLrcxCodec
import dev.gaboron.spwlyrics.codec.LyricsfileCodec
import dev.gaboron.spwlyrics.codec.PetitLyricsWsyCodec
import dev.gaboron.spwlyrics.codec.sourceAttributionLinks
import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsPlaybackContent
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsQualityRanking
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.manualui.ManualSearchController
import dev.gaboron.spwlyrics.integration.manualui.ManualSearchOperations
import dev.gaboron.spwlyrics.provider.KuwoMusicProvider
import dev.gaboron.spwlyrics.provider.LrclibProvider
import dev.gaboron.spwlyrics.provider.LunaBeatRecord
import dev.gaboron.spwlyrics.provider.LunaBeatSearchIndex
import dev.gaboron.spwlyrics.provider.PetitLyricsProvider
import dev.gaboron.spwlyrics.provider.ProviderHttp
import dev.gaboron.spwlyrics.provider.ProviderHttpStatusException
import dev.gaboron.spwlyrics.provider.UnisonProvider
import java.util.Base64
import java.util.concurrent.TimeUnit

internal object ExtendedProvidersChecks {
    fun run() {
        lyricsfileWordSyncAndRanking()
        lrclibRateLimitAndRetryAfterBackoff()
        kuwoLrcxDecodingAndSearchJson()
        petitLyricsXmlAndMhdrobjtGuard()
        lunaBeatIndexMatching()
        unisonAttributionLinks()
        defaultPreferenceConfigCheck()
        manualSearchHidesDisabledSources()
    }

    private fun lyricsfileWordSyncAndRanking() {
        val yaml = buildString {
            appendLine("version: '1.0'")
            appendLine("metadata:")
            appendLine("  title: 'Test Song'")
            appendLine("  artist: 'Tester'")
            appendLine("  duration_ms: 120000")
            appendLine("  instrumental: false")
            appendLine("lines:")
            repeat(6) { i ->
                val base = 10_000L + i * 16_000L
                appendLine("- text: I'm singing line $i")
                appendLine("  start_ms: $base")
                appendLine("  end_ms: ${base + 8_000L}")
                appendLine("  words:")
                appendLine("  - text: 'I''m '")
                appendLine("    start_ms: $base")
                appendLine("  - text: 'singing '")
                appendLine("    start_ms: ${base + 2_000L}")
                appendLine("  - text: 'line '")
                appendLine("    start_ms: ${base + 4_000L}")
                appendLine("  - text: '$i'")
                appendLine("    start_ms: ${base + 6_000L}")
            }
        }
        val doc = checkNotNull(LyricsfileCodec.parse(yaml, LyricsSource.LRCLIB))
        check(doc.quality == LyricsQuality.KARAOKE_SYNCED)
        check(doc.lines.size == 6)
        check(doc.lines.first().words.first().text == "I'm ")
        check(doc.lines.first().words.first().endMs == 12_000L)
        check(doc.lines.first().words.last().endMs == 18_000L)

        // Ensure complete word-synced LRCLIB profile outranks line-synced AMLL.
        val profile = LyricsQualityRanking.profile(doc, 120_000L)
        check(profile.timelineHealthy && profile.bodyComplete && profile.timingCoverage >= 0.95)

        val instrumental = checkNotNull(
            LyricsfileCodec.parse("version: '1.0'\nmetadata:\n  instrumental: true\nlines: []\n", LyricsSource.LRCLIB),
        )
        check(instrumental.isInstrumental)

        // Search must use metadata-only /api/v2/search endpoint and decode boolean sync flags.
        var searchUrl = ""
        val searchHttp = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String {
                searchUrl = url
                return """[
                    {"id":1,"trackName":"A","artistName":"S","albumName":"Al","duration":120.0,"hasWordSync":true,"hasSyncedLyrics":true,"hasPlainLyrics":true,"hasLyricsfile":true},
                    {"id":2,"trackName":"B","artistName":"S","albumName":"Al","duration":120.0,"hasWordSync":false,"hasSyncedLyrics":true,"hasPlainLyrics":true,"hasLyricsfile":false}
                ]"""
            }
            override fun postJson(url: String, body: String, headers: Map<String, String>) = ""
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>) = ""
        }
        val hits = LrclibProvider(searchHttp).search(TrackQuery("A", listOf("S"), "Al"), "A S")
        check(searchUrl.startsWith("https://lrclib.net/api/v2/search?")) { "Expected v2 search endpoint, got $searchUrl" }
        check(hits.map { it.qualityHint } == listOf(LyricsQuality.KARAOKE_SYNCED, LyricsQuality.LINE_SYNCED))

        // Provider prefers lyricsfile word-sync over line-synced syncedLyrics.
        val fakeHttp = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String {
                val escapedYaml = yaml.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
                return """{"id":42,"trackName":"Test Song","artistName":"Tester","duration":120.0,"hasWordSync":true,"syncedLyrics":"[00:10.00]I'm singing line 0","lyricsfile":"$escapedYaml"}"""
            }
            override fun postJson(url: String, body: String, headers: Map<String, String>) = ""
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>) = ""
        }
        val fetched = checkNotNull(
            LrclibProvider(fakeHttp).fetch(LyricsCandidate(LyricsSource.LRCLIB, "42", "Test Song", listOf("Tester"))),
        )
        check(fetched.quality == LyricsQuality.KARAOKE_SYNCED)
    }

    private fun lrclibRateLimitAndRetryAfterBackoff() {
        var clockNanos = 0L
        val sleeps = mutableListOf<Long>()
        var attempts = 0
        val statuses = mutableListOf<ProviderSearchStatus>()
        val retryHttp = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String {
                attempts++
                return when (attempts) {
                    1 -> throw ProviderHttpStatusException(429, retryAfterMillis = 1_500L)
                    2 -> throw ProviderHttpStatusException(429, retryAfterMillis = null)
                    else -> """[{"id":7,"trackName":"Calm","artistName":"Artist","albumName":"Al","duration":180.0,"hasWordSync":true,"hasSyncedLyrics":true}]"""
                }
            }
            override fun postJson(url: String, body: String, headers: Map<String, String>) = ""
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>) = ""
        }
        val provider = LrclibProvider(
            retryHttp,
            minIntervalMillis = 300L,
            maxAttempts = 3,
            retryBudgetMillis = 6_000L,
            nowNanos = { clockNanos },
            sleepMillis = { ms ->
                sleeps += ms
                clockNanos += TimeUnit.MILLISECONDS.toNanos(ms)
            },
        )
        val first = provider.searchManual(TrackQuery("Calm", listOf("Artist"), "Al"), "Calm Artist", 5) {
            statuses += it
        }
        check(first.size == 1 && first.single().remoteId == "7")
        check(attempts == 3)
        // First retry honors Retry-After=1500ms; second retry uses exponential fallback (2000ms).
        check(sleeps == listOf(1_500L, 2_000L)) { "Unexpected backoff sleeps: $sleeps" }
        check(statuses.count { it.phase == ProviderSearchPhase.SEARCHING } == 2)
        check(statuses.last().phase == ProviderSearchPhase.AVAILABLE)

        // Repeated identical search hits cache without issuing another network request.
        val cached = provider.search(TrackQuery("Calm", listOf("Artist"), "Al"), "calm artist", 5)
        check(cached.size == 1 && attempts == 3)

        // Long Retry-After cooldown fails fast on follow-up requests without hitting the server again.
        var cooldownCalls = 0
        var cooldownClock = 0L
        val cooldownHttp = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String {
                cooldownCalls++
                throw ProviderHttpStatusException(429, retryAfterMillis = 60_000L)
            }
            override fun postJson(url: String, body: String, headers: Map<String, String>) = ""
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>) = ""
        }
        val cooldownProvider = LrclibProvider(
            cooldownHttp,
            retryBudgetMillis = 6_000L,
            nowNanos = { cooldownClock },
            sleepMillis = { error("Should not sleep through a 60s Retry-After cooldown") },
        )
        val firstFail = runCatching { cooldownProvider.search(TrackQuery("One", listOf("A"), ""), "One", 5) }.exceptionOrNull()
        check(firstFail is ProviderHttpStatusException && firstFail.statusCode == 429 && cooldownCalls == 1)
        cooldownClock += TimeUnit.SECONDS.toNanos(5)
        val secondFail = runCatching { cooldownProvider.search(TrackQuery("Two", listOf("B"), ""), "Two", 5) }.exceptionOrNull()
        check(secondFail is ProviderHttpStatusException && secondFail.statusCode == 429 && cooldownCalls == 1) {
            "Expected active cooldown to block follow-up request without calling server again"
        }
    }

    private fun kuwoLrcxDecodingAndSearchJson() {
        // Exact Kuwo LRCX sample values verified from live response.
        val lrcx = """
            [kuwo:127]
            [offset:0]
            [00:02.250]<3150,-3150>词<6750,450>：<10350,4050>周<13950,7650>杰<17550,11250>伦
            [00:04.500]<3150,-3150>曲<6750,450>：<10350,4050>周<13950,7650>杰<17550,11250>伦
        """.trimIndent()
        val doc = checkNotNull(KuwoLrcxCodec.parse(lrcx))
        check(doc.quality == LyricsQuality.KARAOKE_SYNCED)
        val firstLine = doc.lines.first()
        check(firstLine.text == "词：周杰伦")
        check(firstLine.words.size == 5)
        check(firstLine.words[0].startMs == 2_250L && firstLine.words[0].endMs == 2_700L)
        check(firstLine.words[1].startMs == 2_700L && firstLine.words[1].endMs == 3_150L)
        check(firstLine.words[4].startMs == 4_050L && firstLine.words[4].endMs == 4_500L)

        val normalized = KuwoMusicProvider.normalizeSingleQuotedJson("{'abslist':[{'NAME':'It\\'s \"OK\"','MUSICRID':'MUSIC_228908'}]}")
        check(normalized == """{"abslist":[{"NAME":"It's \"OK\"","MUSICRID":"MUSIC_228908"}]}""")
    }

    private fun petitLyricsXmlAndMhdrobjtGuard() {
        val wsy = """
            <wsy>
              <line>
                <linestring>Hello world</linestring>
                <word><starttime>1000</starttime><endtime>1500</endtime><wordstring>Hello </wordstring></word>
                <word><starttime>1500</starttime><endtime>2200</endtime><wordstring>world</wordstring></word>
              </line>
            </wsy>
        """.trimIndent()
        val doc = checkNotNull(PetitLyricsWsyCodec.parseXml(wsy))
        check(doc.quality == LyricsQuality.KARAOKE_SYNCED)
        check(doc.lines.single().words.size == 2)

        val plainBytes = Base64.getEncoder().encodeToString("Line one\nLine two".toByteArray())
        val mhdrobjtBytes = Base64.getEncoder().encodeToString("MHDROBJT,   2.00".toByteArray())
        val fakeHttp = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>) = ""
            override fun postJson(url: String, body: String, headers: Map<String, String>) = ""
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>): String {
                val payload = if (values["lyricsType"] == "3") mhdrobjtBytes else plainBytes
                return """<response><status>00000000</status><songs><song><lyricsId>100</lyricsId><title>Song</title><artist>Artist</artist><lyricsData>$payload</lyricsData></song></songs></response>"""
            }
        }
        val fetched = checkNotNull(
            PetitLyricsProvider(fakeHttp).fetch(LyricsCandidate(LyricsSource.PETITLYRICS, "100", "Song", listOf("Artist"))),
        )
        check(fetched.format == LyricsFormat.PLAIN)
        check(fetched.lines.map { it.text } == listOf("Line one", "Line two"))
    }

    private fun lunaBeatIndexMatching() {
        val index = LunaBeatSearchIndex(
            listOf(
                LunaBeatRecord(
                    id = "abc123",
                    title = "年少有为",
                    artists = listOf("李荣浩"),
                    albums = listOf("耳朵", "年少有为 - Single"),
                    sourceIds = mapOf("appleMusicId" to listOf("1411387590", "1438536444"), "qqMusicId" to listOf("004DXFlC0nsTCZ")),
                    path = "lyrics/ab/abc123.ttml",
                    sha256 = "0".repeat(64),
                ),
            ),
        )
        val byId = index.search(
            TrackQuery("Unrelated", listOf("Other"), "", externalIds = mapOf("appleMusicId" to "1438536444")),
            "unrelated",
            5,
            manual = false,
        )
        check(byId.size == 1 && byId.single().remoteId == "abc123")
        check(byId.single().externalIds["appleMusicId"] == "1438536444")

        val byText = index.search(TrackQuery("年少有为", listOf("李荣浩"), ""), "年少有为 李荣浩", 5, manual = true)
        check(byText.size == 1 && byText.single().remoteId == "abc123")
    }

    private fun unisonAttributionLinks() {
        val fakeHttp = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String = """
                {
                  "success": true,
                  "data": {
                    "id": 13529,
                    "videoId": "Ugr4KKK_SqY",
                    "song": "Explorer",
                    "artist": "Justice",
                    "format": "ttml",
                    "lyrics": "<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div><p begin=\"00:01.000\" end=\"00:03.000\"><span begin=\"00:01.000\" end=\"00:02.000\">Hello</span> <span begin=\"00:02.000\" end=\"00:03.000\">world</span></p></div></body></tt>",
                    "submitter": {"keyId": "curator123", "displayName": "boidu"}
                  }
                }
            """.trimIndent()
            override fun postJson(url: String, body: String, headers: Map<String, String>) = ""
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>) = ""
        }
        val doc = checkNotNull(
            UnisonProvider(fakeHttp).fetch(LyricsCandidate(LyricsSource.UNISON, "13529", "Explorer", listOf("Justice"))),
        )
        val links = doc.sourceAttributionLinks()
        check(links.size == 2)
        check(links[0].label == "Lyrics from Unison" && links[0].url == "https://unison.betterlyrics.org/song/Ugr4KKK_SqY")
        check(links[1].label == "提交者 · boidu" && links[1].url == "https://unison.betterlyrics.org/curator/curator123")
    }

    private fun defaultPreferenceConfigCheck() {
        val stream = checkNotNull(ExtendedProvidersChecks::class.java.classLoader.getResourceAsStream("preference_config.json"))
        val json = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val expectedDefaults = mapOf(
            "source_enabled_amll" to true,
            "source_enabled_qq" to true,
            "source_enabled_lrclib" to false,
            "source_enabled_lunabeat" to false,
            "source_enabled_kugou" to true,
            "source_enabled_unison" to false,
            "source_enabled_netease" to true,
            "source_enabled_soda" to false,
            "source_enabled_kuwo" to false,
            "source_enabled_apple" to false,
            "source_enabled_petitlyrics" to false,
            "source_enabled_lrcshare" to false,
            "source_enabled_musicbrainz" to false,
        )
        check("source_enabled_simpmusic" !in json)
        check("source_enabled_musixmatch" !in json)
        for ((key, expected) in expectedDefaults) {
            val regex = Regex(""""key"\s*:\s*"$key"[^}]*"default_value"\s*:\s*(true|false)""")
            val match = checkNotNull(regex.find(json)) { "Missing preference entry for $key" }
            check(match.groupValues[1].toBooleanStrict() == expected) {
                "Expected default_value=$expected for $key, got ${match.groupValues[1]}"
            }
        }
    }

    private fun manualSearchHidesDisabledSources() {
        var enabled = setOf(LyricsSource.AMLL, LyricsSource.QQ, LyricsSource.MUSICBRAINZ)
        val ops = object : ManualSearchOperations {
            override fun currentQuery(): TrackQuery? = null
            override fun searchSource(): String = LyricsSource.MUSICBRAINZ.name
            override fun enabledSources(): Set<LyricsSource> = enabled
            override fun applied(query: TrackQuery) = null
            override fun search(
                query: TrackQuery,
                keywords: String,
                source: LyricsSource?,
                onStatus: (ProviderSearchStatus) -> Unit,
            ): List<CandidateScore> = emptyList()
            override fun preview(candidate: LyricsCandidate) = null
            override fun automatic(query: TrackQuery) = null
            override fun inspect(candidates: List<LyricsCandidate>, report: (LyricsCandidate) -> Unit) = Unit
            override fun apply(query: TrackQuery, candidate: LyricsCandidate, content: LyricsPlaybackContent) = false
            override fun useLocal(query: TrackQuery) = false
            override fun useAutomatic(query: TrackQuery) = false
            override fun delay(query: TrackQuery) = 0
            override fun setDelay(query: TrackQuery, delayMs: Int) = false
            override fun metadata(candidate: LyricsCandidate) = candidate
            override fun editMetadata(query: TrackQuery, candidate: LyricsCandidate, document: LyricsDocument?, preserveDraft: Boolean) = Unit
        }
        ManualSearchController(ops).use { controller ->
            check(controller.enabledSources == listOf(LyricsSource.AMLL, LyricsSource.QQ, LyricsSource.MUSICBRAINZ))
            check(controller.state.source == LyricsSource.MUSICBRAINZ)
            check(controller.state.sourceStatuses.keys == enabled)
            check(LyricsSource.LRCLIB !in controller.state.sourceStatuses)

            // Turning off the currently selected source hides it and resets filter to "全部来源".
            enabled = setOf(LyricsSource.AMLL, LyricsSource.QQ)
            controller.reloadEnabledSources()
            check(controller.enabledSources == listOf(LyricsSource.AMLL, LyricsSource.QQ))
            check(controller.state.source == null)
            check(controller.state.sourceStatuses.keys == enabled)
        }
        // Saved disabled source falls back to null on fresh controller creation.
        ManualSearchController(ops).use { controller ->
            check(controller.state.source == null)
            check(controller.state.sourceStatuses.keys == enabled)
        }
    }
}

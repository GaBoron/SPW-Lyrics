package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.ChorusCoordinator
import dev.gaboron.spwlyrics.application.ChorusResolver
import dev.gaboron.spwlyrics.application.CurrentLyricsSelection
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.CurrentLyricsBridge
import dev.gaboron.spwlyrics.integration.CurrentLyricsState
import dev.gaboron.spwlyrics.integration.LocalApiAdapter
import dev.gaboron.spwlyrics.integration.manualui.ManualMetadataPresentation
import dev.gaboron.spwlyrics.localapi.LocalApiChorus
import dev.gaboron.spwlyrics.localapi.LocalApiJson
import dev.gaboron.spwlyrics.localapi.LocalApiSnapshot
import dev.gaboron.spwlyrics.provider.NeteaseMusicProvider
import dev.gaboron.spwlyrics.provider.ProviderHttp
import dev.gaboron.spwlyrics.storage.CHORUS_CACHE_FILE_NAME
import dev.gaboron.spwlyrics.storage.EmbeddedChorusTags
import dev.gaboron.spwlyrics.storage.FileChorusCache
import dev.gaboron.spwlyrics.storage.FileLyricsCache
import io.github.gaboron.spwhooks.lyrics.HostPlaybackClock
import org.jaudiotagger.tag.id3.ID3v24Frame
import org.jaudiotagger.tag.id3.ID3v24Tag
import org.jaudiotagger.tag.id3.framebody.FrameBodyTXXX
import org.jaudiotagger.tag.mp4.Mp4Tag
import org.jaudiotagger.tag.mp4.field.Mp4TagReverseDnsField
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.management.MBeanServerFactory
import javax.management.openmbean.CompositeData

object ChorusChecks {
    @JvmStatic fun main(args: Array<String>) {
        run()
        println("ChorusChecks passed")
    }

    fun run() {
        providerParsingChecks()
        versionMatchingChecks()
        independentCacheChecks()
        coordinatorChecks()
        apiExposureChecks()
        formattingAndTagChecks()
        manualMetadataDisplayChecks()
    }

    private fun providerParsingChecks() {
        val requests = mutableListOf<String>()
        val http = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String = error("Unexpected GET: $url")
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>): String {
                requests += "$url|${values["ids"]}"
                return when (values["ids"]) {
                    "[1901371647,186016]" -> """{"code":200,"chorus":[{"id":1901371647,"startTime":80615,"endTime":115684},{"id":186016,"startTime":84498,"endTime":142301}]}"""
                    "[100]" -> """{"code":200,"data":[{"id":100,"startTime":10000,"endTime":40000},{"id":101,"startTime":50000,"endTime":40000}]}"""
                    "[404]" -> """{"code":200,"chorus":[],"data":[]}"""
                    "[500]" -> """{"code":400,"msg":"bad"}"""
                    else -> """{"code":200,"chorus":[]}"""
                }
            }
            override fun postJson(url: String, body: String, headers: Map<String, String>): String = error("Unexpected POST JSON")
        }
        val provider = NeteaseMusicProvider(http)

        // Non-numeric / non-positive IDs must be skipped without hitting the network.
        check(provider.fetchChorusBatch(listOf("", "abc", "0", "-5")).isEmpty())
        check(requests.isEmpty())

        val batch = provider.fetchChorusBatch(listOf("1901371647", "186016", "1901371647"))
        check(batch.size == 2)
        check(batch["1901371647"] == TrackChorus(80615L, 115684L, LyricsSource.NETEASE, "1901371647"))
        check(batch["186016"] == TrackChorus(84498L, 142301L, LyricsSource.NETEASE, "186016"))

        // Falls back to "data" array and filters invalid end <= start entries.
        val fallback = provider.fetchChorus("100")
        check(fallback == TrackChorus(10000L, 40000L, LyricsSource.NETEASE, "100"))
        check(provider.fetchChorus("404") == null)
        check(runCatching { provider.fetchChorus("500") }.isFailure)
    }

    private fun versionMatchingChecks() {
        val searchCalls = AtomicInteger(0)
        val http = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String {
                searchCalls.incrementAndGet()
                return when {
                    url.contains("ExactSong") -> """{
                        "code":200,
                        "result":{"songs":[
                            {"id":1001,"name":"ExactSong (Live)","artists":[{"name":"Singer"}],"album":{"name":"Live Tour"},"duration":240000},
                            {"id":1002,"name":"ExactSong","artists":[{"name":"Singer"}],"album":{"name":"Studio Album"},"duration":200000},
                            {"id":1003,"name":"ExactSong","artists":[{"name":"Singer"}],"album":{"name":"Best Of"},"duration":201000}
                        ]}
                    }"""
                    url.contains("WrongVersionOnly") -> """{
                        "code":200,
                        "result":{"songs":[
                            {"id":2001,"name":"WrongVersionOnly (Live)","artists":[{"name":"Singer"}],"album":{"name":"Live"},"duration":200000},
                            {"id":2002,"name":"WrongVersionOnly","artists":[{"name":"Singer"}],"album":{"name":"Extended"},"duration":250000},
                            {"id":2003,"name":"WrongVersionOnly","artists":[{"name":"Cover Band"}],"album":{"name":"Covers"},"duration":200000}
                        ]}
                    }"""
                    else -> """{"code":200,"result":{"songs":[],"songCount":0}}"""
                }
            }

            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>): String {
                return when (values["ids"]) {
                    "[9001]" -> """{"code":200,"chorus":[{"id":9001,"startTime":45000,"endTime":85000}]}"""
                    "[9002]" -> """{"code":200,"chorus":[{"id":9002,"startTime":50000,"endTime":182000}]}"""
                    "[9003]" -> """{"code":200,"chorus":[{"id":9003,"startTime":190000,"endTime":230000}]}"""
                    "[1002,1003]" -> """{"code":200,"chorus":[{"id":1003,"startTime":60000,"endTime":95000}]}"""
                    else -> """{"code":200,"chorus":[]}"""
                }
            }

            override fun postJson(url: String, body: String, headers: Map<String, String>): String = error("Unexpected")
        }
        val provider = NeteaseMusicProvider(http)
        val resolver = ChorusResolver(provider)

        // Fast path 1: explicit NetEase external ID skips search completely.
        val byExternalId = TrackQuery("Any", listOf("Singer"), "Album", durationMs = 200_000L, externalIds = mapOf("ncmMusicId" to "9001"))
        check(resolver.resolve(byExternalId) == TrackChorus(45_000L, 85_000L, LyricsSource.NETEASE, "9001"))
        check(searchCalls.get() == 0)

        // Fast path 2: already-matched NetEase lyrics candidate skips search and clamps slight end overshoot (<= 5s).
        val byCandidate = TrackQuery("Any", listOf("Singer"), "Album", durationMs = 180_000L)
        val candidate = LyricsCandidate(LyricsSource.NETEASE, "9002", "Any", listOf("Singer"), durationMs = 181_000L)
        check(resolver.resolve(byCandidate, candidate) == TrackChorus(50_000L, 180_000L, LyricsSource.NETEASE, "9002"))
        check(searchCalls.get() == 0)

        // Rejects chorus outside local track duration.
        val outOfRange = LyricsCandidate(LyricsSource.NETEASE, "9003", "Any", listOf("Singer"), durationMs = 180_000L)
        check(resolver.resolve(byCandidate, outOfRange) == null)

        // Search path: ignores Live candidate (1001), matches studio versions (1002 & 1003),
        // and picks compatible alternative 1003 when 1002 lacks chorus data.
        val exactQuery = TrackQuery("ExactSong", listOf("Singer"), "Studio Album", durationMs = 200_500L)
        val resolved = resolver.resolve(exactQuery)
        check(resolved == TrackChorus(60_000L, 95_000L, LyricsSource.NETEASE, "1003"))

        // Rejects Live / extended duration / cover versions; never guesses chorus from wrong version.
        val wrongOnly = TrackQuery("WrongVersionOnly", listOf("Singer"), "Original", durationMs = 200_000L)
        check(resolver.resolve(wrongOnly) == null)
    }

    private fun independentCacheChecks() {
        val root = Files.createTempDirectory("spw-chorus-cache-")
        try {
            var now = Instant.parse("2027-01-02T00:00:00Z")
            val clock = object : Clock() {
                override fun getZone() = ZoneOffset.UTC
                override fun withZone(zone: java.time.ZoneId?) = this
                override fun instant() = now
            }
            val queryA = TrackQuery("Song A", listOf("Artist A"), "Album A", path = "C:/music/a.flac")
            val queryB = TrackQuery("Song B", listOf("Artist B"), "Album B", path = "C:/music/b.flac")
            val queryC = TrackQuery("Song C", listOf("Artist C"), "Album C", path = "C:/music/c.flac")
            val chorusA = TrackChorus(40_000L, 75_000L, LyricsSource.NETEASE, "111")
            val chorusB = TrackChorus(50_000L, 85_000L, LyricsSource.NETEASE, "222")
            val chorusC = TrackChorus(60_000L, 95_000L, LyricsSource.NETEASE, "333")

            val chorusCache = FileChorusCache(root, clock = clock, ttl = Duration.ofDays(30), maxEntries = 2)
            chorusCache.putChorus(queryA, chorusA)
            check(Files.isRegularFile(root.resolve(CHORUS_CACHE_FILE_NAME)))
            check(FileChorusCache(root, clock = clock).getChorus(queryA) == chorusA)

            // Lyrics cache maintenance (purgeObsolete) must preserve independent 副歌.json.
            val lyricsCache = FileLyricsCache(root, clock = clock)
            lyricsCache.prepare()
            lyricsCache.purgeObsolete()
            check(Files.isRegularFile(root.resolve(CHORUS_CACHE_FILE_NAME)))
            check(FileChorusCache(root, clock = clock).getChorus(queryA) == chorusA)
            check("副歌.json" in Files.readString(root.resolve("缓存说明.txt")))

            // Capacity eviction removes oldest entry.
            now = now.plusSeconds(10)
            chorusCache.putChorus(queryB, chorusB)
            now = now.plusSeconds(10)
            chorusCache.putChorus(queryC, chorusC)
            check(chorusCache.getChorus(queryA) == null)
            check(chorusCache.getChorus(queryB) == chorusB)
            check(chorusCache.getChorus(queryC) == chorusC)

            // TTL expiry returns null.
            now = now.plus(Duration.ofDays(31))
            check(chorusCache.getChorus(queryB) == null)

            // Corrupted file recovers gracefully.
            Files.writeString(root.resolve(CHORUS_CACHE_FILE_NAME), "{broken json")
            check(FileChorusCache(root, clock = clock).getChorus(queryC) == null)
            FileChorusCache(root, clock = clock).putChorus(queryA, chorusA)
            check(FileChorusCache(root, clock = clock).getChorus(queryA) == chorusA)
        } finally {
            runCatching { root.toFile().deleteRecursively() }
        }
    }

    private fun coordinatorChecks() {
        val root = Files.createTempDirectory("spw-chorus-coord-")
        try {
            val httpCalls = AtomicInteger(0)
            val http = object : ProviderHttp {
                override fun get(url: String, headers: Map<String, String>): String = error("Unexpected GET")
                override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>): String {
                    httpCalls.incrementAndGet()
                    return """{"code":200,"chorus":[{"id":777,"startTime":30000,"endTime":65000}]}"""
                }
                override fun postJson(url: String, body: String, headers: Map<String, String>): String = error("Unexpected")
            }
            val cache = FileChorusCache(root)
            val resolvedLatch = CountDownLatch(1)
            val resolvedRef = AtomicReference<TrackChorus?>(null)
            val coordinator = ChorusCoordinator(
                cache = cache,
                resolver = ChorusResolver(NeteaseMusicProvider(http)),
                onResolved = { _, chorus ->
                    resolvedRef.set(chorus)
                    resolvedLatch.countDown()
                },
            )
            try {
                val query = TrackQuery("Fast", listOf("Singer"), "Album", durationMs = 200_000L, externalIds = mapOf("ncmMusicId" to "777"))
                // getCached never triggers network calls.
                check(coordinator.getCached(query) == null && httpCalls.get() == 0)
                coordinator.ensure(query)
                check(resolvedLatch.await(5, TimeUnit.SECONDS))
                val expected = TrackChorus(30_000L, 65_000L, LyricsSource.NETEASE, "777")
                check(resolvedRef.get() == expected)
                check(coordinator.getCached(query) == expected)
                // Second ensure hits cache without another HTTP request.
                check(coordinator.ensure(query) == null)
                check(httpCalls.get() == 1)
            } finally {
                coordinator.close()
            }
        } finally {
            runCatching { root.toFile().deleteRecursively() }
        }
    }

    private fun apiExposureChecks() {
        val mbeanServer = MBeanServerFactory.newMBeanServer()
        val query = TrackQuery("Chorus Song", listOf("Artist"), "Album", path = "C:\\music\\chorus.flac", durationMs = 210_000L, trackId = "id-c")
        val doc = LyricsDocument(LyricsSource.AMLL, LyricsFormat.LRC, listOf(LyricLine(1_000L, 3_000L, "hello")))
        val chorusRef = AtomicReference<TrackChorus?>(null)
        val state = CurrentLyricsState(
            current = { query },
            selection = { CurrentLyricsSelection(query, doc, 0, false, 1L, false, false) },
            original = { _, _ -> null },
            chorus = { chorusRef.get() },
        )
        val bridge = CurrentLyricsBridge(state, canOpenSearch = { false }, open = { _, _ -> }, match = { _, _ -> }, server = mbeanServer)
        bridge.start()
        try {
            val before = mbeanServer.getAttribute(CurrentLyricsBridge.NAME, "Snapshot") as CompositeData
            val revBefore = before["revision"] as Long
            val trackRevBefore = before["trackRevision"] as Long
            check(before["chorusStartMs"] == -1L && before["chorusEndMs"] == -1L && before["chorusSource"] == "")

            val adapter = LocalApiAdapter(state, externalPlayback = { null }, hostPlaying = { true }, hostClock = HostPlaybackClock())
            check(adapter.readSource().chorus == null)

            // Once chorus arrives asynchronously, revision increments while trackRevision stays the same.
            chorusRef.set(TrackChorus(80_615L, 115_684L, LyricsSource.NETEASE, "1901371647"))
            val after = mbeanServer.getAttribute(CurrentLyricsBridge.NAME, "Snapshot") as CompositeData
            check((after["revision"] as Long) > revBefore)
            check(after["trackRevision"] == trackRevBefore)
            check(after["chorusStartMs"] == 80_615L && after["chorusEndMs"] == 115_684L && after["chorusSource"] == "NETEASE")

            val localSource = adapter.readSource()
            check(localSource.chorus == LocalApiChorus(80_615L, 115_684L, "NETEASE"))
            val encoded = LocalApiJson.encodeToString(
                LocalApiSnapshot(
                    sessionId = localSource.sessionId,
                    revision = localSource.revision,
                    trackRevision = localSource.trackRevision,
                    active = localSource.active,
                    identity = dev.gaboron.spwlyrics.localapi.LocalApiIdentity(localSource.sessionId, localSource.trackRevision, localSource.trackKey),
                    track = localSource.track,
                    playback = adapter.readPlayback(localSource).toDto(),
                    lyrics = localSource.lyrics,
                    chorus = localSource.chorus,
                    emittedAtMs = 1_700_000_000_000L,
                ),
            )
            val decoded = LocalApiJson.decodeFromString<LocalApiSnapshot>(encoded)
            check(decoded.chorus == LocalApiChorus(80_615L, 115_684L, "NETEASE"))
        } finally {
            bridge.close()
        }
    }

    private fun formattingAndTagChecks() {
        val chorus = TrackChorus(80_615L, 115_684L, LyricsSource.NETEASE, "1901371647")
        check(chorus.formatRange() == "01:20.615 - 01:55.684")
        check(TrackChorus.parseRange("01:20.615 - 01:55.684")?.let { it.startMs == 80_615L && it.endMs == 115_684L } == true)
        check(TrackChorus.parseRange("80615~115684")?.let { it.startMs == 80_615L && it.endMs == 115_684L } == true)
        check(TrackChorus.parseRange("02:00.000 - 01:00.000") == null)
        check(TrackChorus.normalizeRange("80615 - 115684") == "01:20.615 - 01:55.684")
        check(TrackChorus.normalizeRange("   ") == "")
        check(runCatching { TrackChorus.normalizeRange("invalid") }.isFailure)
        check(TrackChorus.splitRaw("01:20.615 - 01:55.684") == ("01:20.615" to "01:55.684"))
        check(TrackChorus.joinRaw("", "") == "")

        // ID3v24 preserves unrelated TXXX frames while updating/removing CHORUS.
        val id3 = ID3v24Tag()
        id3.addField(ID3v24Frame("TXXX").apply { body = FrameBodyTXXX(3, "REPLAYGAIN_TRACK_GAIN", "-6.5 dB") })
        EmbeddedChorusTags.write(id3, "01:20.615 - 01:55.684")
        check(EmbeddedChorusTags.read(id3) == "01:20.615 - 01:55.684")
        check(id3.getFields("TXXX").size == 2)
        EmbeddedChorusTags.write(id3, "")
        check(EmbeddedChorusTags.read(id3).isEmpty())
        check(id3.getFields("TXXX").size == 1)

        // VorbisComment round-trip.
        val vorbis = VorbisCommentTag()
        EmbeddedChorusTags.write(vorbis, "00:45.000 - 01:15.000")
        check(EmbeddedChorusTags.read(vorbis) == "00:45.000 - 01:15.000")
        EmbeddedChorusTags.write(vorbis, "")
        check(EmbeddedChorusTags.read(vorbis).isEmpty())

        // MP4 reverse-DNS preserves unrelated custom atoms.
        val mp4 = Mp4Tag()
        mp4.addField(Mp4TagReverseDnsField(Mp4TagReverseDnsField.IDENTIFIER, "com.apple.iTunes", "iTunNORM", "abc"))
        EmbeddedChorusTags.write(mp4, "01:00.000 - 01:30.000")
        check(EmbeddedChorusTags.read(mp4) == "01:00.000 - 01:30.000")
        check(mp4.getFields(Mp4TagReverseDnsField.IDENTIFIER).size == 2)
        EmbeddedChorusTags.write(mp4, "")
        check(EmbeddedChorusTags.read(mp4).isEmpty())
        check(mp4.getFields(Mp4TagReverseDnsField.IDENTIFIER).size == 1)
    }

    private fun manualMetadataDisplayChecks() {
        val qqCandidate = LyricsCandidate(LyricsSource.QQ, "qq-1", "Song", listOf("Singer"), "Album", durationMs = 200_000L)
        val chorus = TrackChorus(80_615L, 115_684L, LyricsSource.NETEASE, "1901371647")
        val groups = ManualMetadataPresentation.groups(qqCandidate, emptyMap(), chorus)
        val songEntries = groups.first { it.title == "歌曲信息" }.entries
        check(("副歌点" to "01:20.615 - 01:55.684") in songEntries)
    }
}

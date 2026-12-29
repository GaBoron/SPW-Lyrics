package dev.gaboron.spwlyrics.regression

import dev.gaboron.spw.api.ExternalPlayback
import dev.gaboron.spwlyrics.application.AutomaticReplacementPolicy
import dev.gaboron.spwlyrics.application.LyricsLoadCoordinator
import dev.gaboron.spwlyrics.application.LyricsLoadPhase
import dev.gaboron.spwlyrics.application.LyricsOutputRouter
import dev.gaboron.spwlyrics.application.LyricsRefreshBridge
import dev.gaboron.spwlyrics.application.LyricsResolver
import dev.gaboron.spwlyrics.application.ResolvedLyrics
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.codec.lrcRedSourceUrl
import dev.gaboron.spwlyrics.codec.selectParts
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsContentMode
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.domain.LyricsPlaybackContent
import dev.gaboron.spwlyrics.domain.LyricsPreferences
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.EXTERNAL_SOURCE_OFFSET
import dev.gaboron.spwlyrics.integration.JmxLyricsOutput
import dev.gaboron.spwlyrics.integration.manualui.CandidateColumn
import dev.gaboron.spwlyrics.integration.manualui.CandidateSort
import dev.gaboron.spwlyrics.provider.LyricsProvider
import dev.gaboron.spwlyrics.provider.LrcRedClient
import dev.gaboron.spwlyrics.provider.ProviderHttp
import dev.gaboron.spwlyrics.storage.CachedLyrics
import dev.gaboron.spwlyrics.storage.FileLyricsCache
import dev.gaboron.spwlyrics.storage.LyricsCache
import dev.gaboron.spwlyrics.storage.ManualOverride
import dev.gaboron.spwlyrics.storage.LyricsDelaySettings
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.management.ObjectName
import javax.management.openmbean.CompositeData
import kotlinx.serialization.json.Json

internal object ManualLyricsChecks {
    private val source = LyricsSource.AMLL
    private val query = TrackQuery("Test song", listOf("Artist"), "Album", path = "/test/song.flac")
    private val candidate = LyricsCandidate(source, "1", query.title, query.artists)
    private val refresh = object : LyricsRefreshBridge {
        override fun reloadCurrentLyrics() = true
    }
    private val romanOnly = setOf(LyricsPart.ROMANIZATION)
    private val originalAndRoman = romanOnly + LyricsPart.ORIGINAL
    private val codec = TtmlCodec()
    private val original = codec.parse("""
        <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"
          xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xmlns:test="urn:test">
          <head><metadata><test:marker value="preserve"/>
            <itunes:translations><itunes:translation><itunes:text for="L1">Linked translation</itunes:text>
            </itunes:translation></itunes:translations>
          </metadata></head>
          <body><div>
            <p itunes:key="L1" begin="1s" end="3s"><span begin="1s" end="2s">Original</span><span ttm:role="x-roman">Romanized</span></p>
            <p begin="1s" end="3s" ttm:role="x-translation">Standalone translation</p>
            <p begin="3s" end="4s">Untranslated</p>
          </div></body>
        </tt>
    """.trimIndent(), source)

    fun run() {
        durationSortHandlesMissingValues()
        projectionPreservesTtml()
        playbackEncodesSeparateSecondaryLines()
        togetherUsesPlaybackSplForTtml()
        localTtmlRefreshesOnlyOnChange()
        externalPlaybackOutput()
        automaticContentChangesReuseFullCache()
        manualSelectionSurvivesRefetch()
        manualOverridePersistenceFailureAbortsApply()
        lrcRedAttributionStaysOutsideLyrics()
        ManualPlaybackChecks.run()
    }

    private fun durationSortHandlesMissingValues() {
        val unknown = MatchEngine.score(query, candidate)
        val longer = MatchEngine.score(query, candidate.copy(remoteId = "2", durationMs = 600_000L))
        val shorter = MatchEngine.score(query, candidate.copy(remoteId = "3", durationMs = 120_000L))

        val input = listOf(unknown, longer, shorter)
        val ascending = CandidateSort().select(CandidateColumn.DURATION)
        check(ascending.rows(input, null, null) == listOf(unknown, shorter, longer))
        val descending = ascending.select(CandidateColumn.DURATION)
        check(descending.rows(input, null, null) == listOf(longer, shorter, unknown))
        check(CandidateSort.restore(descending.storedValue) == descending)
        check(descending.select(CandidateColumn.DURATION) == ascending)
        check(CandidateSort.restore("SCORE").descending)
        val preference = descending.select(CandidateColumn.PREFERENCE)
        check(preference.rows(input, null, null) == input)
        check(preference.select(CandidateColumn.PREFERENCE).rows(input, null, longer) == listOf(longer, shorter, unknown))
    }

    private fun playbackEncodesSeparateSecondaryLines() {
        val row = LyricLine(text = "Original", translation = "Translation\n\nMore translation", romanization = "Romanized")
        val plain = LyricsDocument(source, LyricsFormat.PLAIN, listOf(row))
        check(SpwLyricsEncoder.encode(plain) == "Original\nTranslation\nMore translation\nRomanized")
        check(SpwLyricsEncoder.playbackSpl(plain, 0, 120_500, SpwLyricsEncoder.encode(plain)).lines() == listOf(
            "[00:00.000]Original[02:00.500]",
            "[00:00.000]Translation",
            "[00:00.000]More translation",
            "[00:00.000]Romanized",
        ))

        val timed = LyricsDocument(source, LyricsFormat.LRC, listOf(row.copy(startMs = 1_000L, endMs = 3_000L)))
        check(SpwLyricsEncoder.encode(timed, delayMs = 250).lines() == listOf(
            "[00:01.250]Original[00:03.250]",
            "[00:01.250]Translation",
            "[00:01.250]More translation",
            "[00:01.250]Romanized",
        ))
    }

    private fun togetherUsesPlaybackSplForTtml() {
        val song = query.copy(trackId = "41")
        val document = LyricsDocument(source, LyricsFormat.TTML, listOf(
            LyricLine(1000, 3000, "一二", listOf(LyricWord(1000, 1400, "一"), LyricWord(2000, 3000, "二")),
                translation = "one two", romanization = "yi er"),
            LyricLine(4000, 5000, "结束"),
        ), rawTtml = "<tt/>", romanizationFirst = true)
        val worker = Executors.newSingleThreadScheduledExecutor()
        LyricsOutputRouter(JmxLyricsOutput(), isCurrent = { true }, worker = worker).use { output ->
            output.offer(song, document, 250)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(output.currentSelection()?.document == document)
            val spl = output.render(song, document, 250)
            check(spl == """
                [00:01.250]<00:01.250>一<00:01.650><00:02.250>二[00:03.250]
                [00:01.250]yi er
                [00:01.250]one two
                [00:04.250]结束[00:05.250]
            """.trimIndent())
            val selected = document.selectParts(originalAndRoman)
            check(output.render(song, selected, 0) == """
                [00:01.000]<00:01.000>一<00:01.400><00:02.000>二[00:03.000]
                [00:01.000]yi er
                [00:04.000]结束[00:05.000]
            """.trimIndent())
            val next = song.copy(trackId = "42", path = "/test/next.flac")
            output.followHost(next)
            check(output.currentSelection()?.document == null)
            check(output.render(next, LyricsDocument(source, LyricsFormat.PLAIN, listOf(LyricLine(text = "纯音乐"))), 0) == "")
        }
    }

    private fun localTtmlRefreshesOnlyOnChange() {
        val worker = Executors.newSingleThreadScheduledExecutor()
        val output = LyricsOutputRouter(JmxLyricsOutput(), isCurrent = { it == query }, worker = worker)
        val delays = object : LyricsDelaySettings {
            var value = 0
            override fun get(query: TrackQuery) = value
            override fun set(query: TrackQuery, delayMs: Int) {
                value = delayMs
            }
        }
        var reloads = 0
        val bridge = object : LyricsRefreshBridge {
            override fun reloadCurrentLyrics(): Boolean {
                reloads++
                return true
            }
        }
        LyricsLoadCoordinator(MemoryCache(), LyricsResolver(emptyList()), bridge, delays = delays, output = output).use { coordinator ->
            fun load() = coordinator.onLoad(query, LyricsLoadPhase.BEFORE_LOCAL, AutomaticReplacementPolicy.ALWAYS,
                localTtml = { original })
            val initial = checkNotNull(load())
            check(load() == initial)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(reloads == 0)
            check(coordinator.setDelay(query, 250))
            check(load() == SpwLyricsEncoder.encode(original, 250))
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(reloads == 1)
            val selected = checkNotNull(coordinator.currentLyrics())
            check(selected.delayMs == 250 && selected.document?.rawTtml == original.rawTtml)
        }
        check(worker.awaitTermination(5, TimeUnit.SECONDS))
        check(output.currentSelection() == null)
    }

    private fun externalPlaybackOutput() {
        ExternalPlayback("test-output").use { provider ->
            val track = ExternalPlayback.Track("test:one", query.title, "Artist", "", "", 60_000)
            provider.publish(track, true, false, 500, 80, 1.0)
            val id = provider.identity()
            val song = query.copy(playbackProvider = id.provider(), playbackUri = id.uri(),
                playbackSessionId = id.sessionId(), playbackTrackRevision = id.trackRevision(), playbackObjectName = id.endpoint())
            val worker = Executors.newSingleThreadScheduledExecutor()
            fun lyrics() = ManagementFactory.getPlatformMBeanServer()
                .getAttribute(ObjectName(id.endpoint()), "Lyrics") as CompositeData?
            fun sync() = worker.submit {}.get(5, TimeUnit.SECONDS)
            val document = original.copy(metadata = mapOf(EXTERNAL_SOURCE_OFFSET to listOf("100")))
            LyricsOutputRouter(JmxLyricsOutput(), isCurrent = { provider.isCurrent(id) }, worker = worker).use { output ->
                output.offer(song, document, 250)
                sync()
                val received = checkNotNull(lyrics())
                check(received["format"] == "ttml" && received["content"] == original.rawTtml)
                check(received["spl"] == SpwLyricsEncoder.encode(document) && received["offsetMs"] == 350L)
                provider.publish(track, true, true, 500, 80, 1.0)
                output.setDelay(song, -200)
                sync()
                check(lyrics()?.get("offsetMs") == -100L)
                output.followHost(song)
                sync()
                check(lyrics() == null)
                output.offer(song, document, 0)
                sync()
                check(lyrics() != null)
            }
            check(worker.awaitTermination(5, TimeUnit.SECONDS))
            check(lyrics() == null)
        }
    }

    private fun projectionPreservesTtml() {
        check(original.selectParts(LyricsPart.ALL) === original)
        val kept = original.selectParts(originalAndRoman)
        val xml = checkNotNull(kept.rawTtml)
        check("preserve" in xml && "itunes:key" in xml)
        check("Linked translation" !in xml && "Standalone translation" !in xml)
        val restored = codec.parse(xml, source).lines.first()
        check(restored.text == "Original" && restored.words.single().startMs == 1_000L)
        check(restored.translation == null && restored.romanization == "Romanized")
        val lyricsOnly = original.selectParts(setOf(LyricsPart.ORIGINAL))
        check("Romanized" !in checkNotNull(lyricsOnly.rawTtml))

        val promoted = original.selectParts(romanOnly)
        val row = codec.parse(checkNotNull(promoted.rawTtml), source).lines.single()
        check(row.text == "Romanized" && row.startMs == 1_000L && row.endMs == 3_000L && row.words.isEmpty())

        val plain = LyricsDocument(source, LyricsFormat.PLAIN, listOf(LyricLine(text = "Original", romanization = "Romanized")))
        check(SpwLyricsEncoder.encode(plain.selectParts(originalAndRoman)) == "Original\nRomanized")
    }

    private fun automaticContentChangesReuseFullCache() {
        val cache = MemoryCache()
        val preferences = LyricsPreferences(enabledSources = setOf(source))
        val resolver = LyricsResolver(emptyList(), preferences = { preferences })
        val row = LyricLine(startMs = 1_000L, endMs = 3_000L, text = "Original", translation = "Translation", romanization = "Romanized")
        val full = LyricsDocument(source, LyricsFormat.LRC, listOf(row, row.copy(startMs = 4_000L, endMs = 5_000L,
            text = "No secondary text", translation = null, romanization = null)))
        cache.putLyrics(query, resolver.toCache(ResolvedLyrics(candidate, full, resolver.selectionKey())))
        var mode = LyricsContentMode.DEFAULT
        var refreshes = 0
        val bridge = object : LyricsRefreshBridge {
            override fun reloadCurrentLyrics(): Boolean {
                refreshes++
                return true
            }
        }

        LyricsLoadCoordinator(cache, resolver, bridge, defaultContentMode = { mode }).use { coordinator ->
            fun render() = coordinator.onLoad(query, LyricsLoadPhase.BEFORE_LOCAL, AutomaticReplacementPolicy.ALWAYS)
            val expected = mapOf(
                "romanization_translation" to listOf("Romanized", "Translation"),
                "translation_romanization" to listOf("Translation", "Romanized"),
                "translation" to listOf("Translation"),
                "romanization" to listOf("Romanized"),
                "original" to emptyList(),
            )
            check(LyricsContentMode.fromConfigValue("unknown") == LyricsContentMode.ROMANIZATION_TRANSLATION)
            for ((value, secondary) in expected) {
                mode = LyricsContentMode.fromConfigValue(value)
                val lines = checkNotNull(render()).lines()
                check(lines == listOf("[00:01.000]Original[00:03.000]") +
                    secondary.map { "[00:01.000]$it" } + "[00:04.000]No secondary text[00:05.000]")
            }
            coordinator.contentChanged()
            check(refreshes == 1)
            check(cache.getLyrics(query)?.document == full)
            check(coordinator.previewAutomatic(query)?.document == full)
        }
    }

    private fun lrcRedAttributionStaysOutsideLyrics() {
        val isrc = "USAAA2600001"
        val url = "https://lrc.red/s/$isrc"
        val ttml = checkNotNull(original.rawTtml)
        val client = LrcRedClient(object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String {
                check(url == "https://lrc.red/s/$isrc.ttml")
                return ttml
            }
            override fun postJson(url: String, body: String, headers: Map<String, String>): String = error("Unexpected POST")
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>): String = error("Unexpected POST")
        })
        val fetched = checkNotNull(client.fetch(candidate.copy(source = LyricsSource.APPLE, remoteId = "lrc.red:$isrc")))
        check(fetched.lrcRedSourceUrl() == url)
        check(fetched.rawTtml == ttml && "lrc.red" !in SpwLyricsEncoder.encode(fetched))
    }

    private fun manualSelectionSurvivesRefetch() {
        val cache = MemoryCache()
        val provider = object : LyricsProvider {
            override val source = ManualLyricsChecks.source
            override fun search(query: TrackQuery, keywords: String, limit: Int) = listOf(candidate)
            override fun fetch(candidate: LyricsCandidate) = original
        }
        val policy = AutomaticReplacementPolicy.MANUAL_ONLY
        val phase = LyricsLoadPhase.BEFORE_LOCAL

        LyricsLoadCoordinator(cache, LyricsResolver(listOf(provider)), refresh).use { coordinator ->
            coordinator.onLoad(query, phase, policy)
            check(coordinator.applyManual(query, candidate, LyricsPlaybackContent(romanOnly)))
            val rendered = checkNotNull(coordinator.onLoad(query, phase, policy))
            check("Romanized" in rendered && "Original" !in rendered)
            check(cache.getLyrics(query)?.document == original)
        }

        val encoded = Json.encodeToString(checkNotNull(cache.getOverride(query)))
        cache.putOverride(query, Json.decodeFromString<ManualOverride>(encoded))
        check(Json.decodeFromString<ManualOverride>("""{"local":false}""").parts == LyricsPart.ALL)
        cache.removeLyrics(query)
        val executor = Executors.newSingleThreadExecutor()
        LyricsLoadCoordinator(cache, LyricsResolver(listOf(provider)), refresh, executor = executor).use { coordinator ->
            check(coordinator.manualSelection(query)?.content?.parts == romanOnly)
            check(coordinator.onLoad(query, phase, policy) == null)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            val rendered = checkNotNull(coordinator.onLoad(query, phase, policy))
            check("Romanized" in rendered && "Original" !in rendered && "translation" !in rendered)
            check(coordinator.preview(candidate)?.document == original)
            val preferred = LyricsContentMode.DEFAULT.content
            check(coordinator.applyManual(query, candidate, preferred))
            val all = checkNotNull(coordinator.onLoad(query, phase, policy))
            check("Original" in all && "translation" in all && "Romanized" in all)
            check(all.indexOf("Romanized") < all.indexOf("Standalone translation"))
            check(Json.decodeFromString<ManualOverride>(Json.encodeToString(checkNotNull(cache.getOverride(query)))).content == preferred)
        }
    }

    private fun manualOverridePersistenceFailureAbortsApply() {
        val root = Files.createTempDirectory("spw-override-failure-check")
        try {
            val storeFile = root.resolve("手动匹配.json")
            Files.writeString(storeFile, "{corrupted")
            val cache = FileLyricsCache(root)
            val provider = object : LyricsProvider {
                override val source = ManualLyricsChecks.source
                override fun search(query: TrackQuery, keywords: String, limit: Int) = listOf(candidate)
                override fun fetch(candidate: LyricsCandidate) = original
            }
            var reloads = 0
            val countingRefresh = object : LyricsRefreshBridge {
                override fun reloadCurrentLyrics(): Boolean {
                    reloads++
                    return true
                }
            }
            LyricsLoadCoordinator(cache, LyricsResolver(listOf(provider)), countingRefresh).use { coordinator ->
                coordinator.onLoad(query, LyricsLoadPhase.BEFORE_LOCAL, AutomaticReplacementPolicy.MANUAL_ONLY)
                check(runCatching { coordinator.applyManual(query, candidate, LyricsPlaybackContent()) }.isFailure)
                check(runCatching { coordinator.useLocal(query) }.isFailure)
                check(runCatching { coordinator.useAutomatic(query) }.isFailure)
                check(reloads == 0)
                check(cache.getLyrics(query) == null)
                check(Files.readString(storeFile) == "{corrupted")

                // After the corrupted store is removed, manual operations succeed again.
                Files.deleteIfExists(storeFile)
                check(coordinator.applyManual(query, candidate, LyricsPlaybackContent()))
                check(reloads == 1)
                check(cache.getOverride(query)?.candidate == candidate)
                check(cache.getLyrics(query)?.document == original)
            }
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private class MemoryCache : LyricsCache {
        private var lyrics: CachedLyrics? = null
        private val overrides = mutableMapOf<String, ManualOverride>()

        override fun getLyrics(query: TrackQuery) = lyrics
        override fun putLyrics(query: TrackQuery, lyrics: CachedLyrics) { this.lyrics = lyrics }
        override fun removeLyrics(query: TrackQuery) { lyrics = null }
        override fun getOverride(query: TrackQuery) = overrides[query.key]
        override fun putOverride(query: TrackQuery, override: ManualOverride): Boolean { overrides[query.key] = override; return true }
        override fun removeOverride(query: TrackQuery): Boolean { overrides.remove(query.key); return true }
    }
}

package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.AutomaticReplacementPolicy
import dev.gaboron.spwlyrics.application.LyricsLoadCoordinator
import dev.gaboron.spwlyrics.application.LyricsLoadPhase
import dev.gaboron.spwlyrics.application.LyricsRefreshBridge
import dev.gaboron.spwlyrics.application.LyricsResolver
import dev.gaboron.spwlyrics.application.ResolvedLyrics
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.provider.AmllProvider
import dev.gaboron.spwlyrics.provider.AmllRecord
import dev.gaboron.spwlyrics.provider.AmllSearchIndex
import dev.gaboron.spwlyrics.provider.ProviderHttp
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object AmllCompetitionChecks {
    private val track = TrackQuery("Dawn", listOf("Singer"), "New release", externalIds = mapOf("ncmMusicId" to "42"))

    fun run() {
        val exact = AmllRecord("id", listOf("Dawn"), track.artists, emptyList(),
            mapOf("ncmMusicId" to listOf("41", "42")), null)
        val alias = exact.copy(id = "alias", titles = listOf("黎明", "Dawn"), ids = emptyMap())
        val index = AmllSearchIndex(listOf(alias, exact))
        val matches = index.search(track, "Dawn Singer New release", 10, manual = false)
        check(matches.map { it.remoteId } == listOf("id", "alias"))
        check(MatchEngine.alternatives(MatchEngine.decide(track, matches)).size == 2)
        check(index.search(track, "黎明 extra", 10, manual = true).single().remoteId == "alias")
        check(index.search(track, "unrelated", 10, manual = true).isEmpty())
        check(MatchEngine.score(track.copy(title = "黎明 (Dawn)"), matches.first()).passesAutomaticGate)
        val localized = track.copy(title = "黎明", externalIds = mapOf("neteaseId" to "42"))
        val byId = index.search(localized, localized.title, 1, manual = false).single()
        check(byId.remoteId == "id" && MatchEngine.score(localized, byId).passesAutomaticGate)
        check(!MatchEngine.score(localized, byId.copy(title = "黄昏")).passesAutomaticGate)
        compete(cached = false)
        compete(cached = true)
    }

    private fun compete(cached: Boolean) {
        val root = Files.createTempDirectory("amll-competition-")
        val file = root.resolve("raw-lyrics-index.jsonl")
        val release = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val http = object : ProviderHttp {
            override fun get(url: String, headers: Map<String, String>): String {
                if (url == AmllProvider.INDEX_URL) {
                    check(release.await(5, TimeUnit.SECONDS))
                    return """{"rawLyricFile":"new.ttml","metadata":[["musicName",["黎明"]],["alias",["Dawn"]],["artists",["Singer"]]]}"""
                }
                check(url.endsWith("/new.ttml"))
                return """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
                    <body><div><p begin="1s" end="3s"><span begin="1s" end="2s">甲乙</span><span begin="2s" end="3s">丙丁</span>
                    <span ttm:role="x-translation">Translation</span></p></div></body></tt>"""
            }

            override fun postJson(url: String, body: String, headers: Map<String, String>) = error("Unexpected POST")
            override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>) = error("Unexpected POST")
        }
        val bridge = object : LyricsRefreshBridge {
            override fun reloadCurrentLyrics(): Boolean {
                ready.countDown()
                return true
            }
        }
        try {
            if (cached) {
                Files.writeString(file, """{"id":"old","metadata":[["musicName",["Other"]]]}""")
                Files.setLastModifiedTime(file, FileTime.fromMillis(0))
            }
            val resolver = LyricsResolver(listOf(AmllProvider(root, http)))
            val cache = ManualLyricsChecks.MemoryCache()
            LyricsLoadCoordinator(cache, resolver, bridge).use { coordinator ->
                if (cached) {
                    val candidate = LyricsCandidate(LyricsSource.QQ, "qq", track.title, track.artists)
                    val doc = LyricsDocument(LyricsSource.QQ, LyricsFormat.LRC, listOf(
                        LyricLine(1000, 3000, "甲乙丙丁", listOf(LyricWord(1000, 2000, "甲乙"), LyricWord(2000, 3000, "丙丁"))),
                    ))
                    check(!resolver.shouldUpgrade(doc))
                    cache.putLyrics(track, resolver.toCache(ResolvedLyrics(candidate, doc, resolver.selectionKey())))
                }
                val initial = coordinator.onLoad(track, LyricsLoadPhase.BEFORE_LOCAL, AutomaticReplacementPolicy.ALWAYS)
                check((initial != null) == cached)
                release.countDown()
                check(ready.await(8, TimeUnit.SECONDS)) { "AMLL did not rejoin, cached=$cached" }
                check(cache.getLyrics(track)?.candidate?.remoteId == "new.ttml")
            }
        } finally {
            release.countDown()
            Files.deleteIfExists(file)
            Files.delete(root)
        }
    }
}

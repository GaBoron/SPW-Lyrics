package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.provider.ProviderHttp
import dev.gaboron.spwlyrics.provider.SodaMusicProvider
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentHashMap

internal object SodaMusicChecks {
    private val query = TrackQuery("蓝莲花", listOf("许巍"), "今天")

    fun run() {
        searchResolvesTrackDetails()
        distinguishesEmptyResultsFromFailure()
        fallsBackWhenSeoHasNoUsableLyrics()
    }

    private fun searchResolvesTrackDetails() {
        val calls = ConcurrentHashMap<String, Int>()
        SodaMusicProvider(http { uri ->
            when (uri.path) {
                "/luna/pc/sug" -> {
                    check(uri.host == "api.qishui.com")
                    check(parameter(uri, "q") == "蓝莲花 & 许巍")
                    """{"sugs":[
                        {"content_type":"album","entity":{"album":{"id":"99"}}},
                        {"content_type":"track","suggestion":"许巍 蓝莲花","entity":{"track":{"id":"1"}}},
                        {"content_type":"track","entity":{"track":{"id":"1"}}},
                        {"content_type":"track","entity":{"track":{"id":"2"}}},
                        {"content_type":"track","entity":{"track":{"id":"3"}}},
                        {"content_type":"track","entity":{"track":{"id":"4"}}}
                    ]}"""
                }
                "/luna/h5/track_v2" -> {
                    check(uri.host == "beta-luna.douyin.com")
                    val id = parameter(uri, "track_id")
                    calls.merge(id, 1, Int::plus)
                    when (id) {
                        "1" -> """{"track":{"id":"1","name":"蓝莲花","artists":[{"name":"许巍"}],"album":{"name":"今天"},"duration":270524}}"""
                        "2" -> """{"status_info":{"status_code":1000004}}"""
                        "3" -> """{"track":{"id":"30","name":"错误的曲目"}}"""
                        "4" -> """{"track":{"id":"4","name":"蓝莲花","artists":[{"name":"翻唱歌手"}]}}"""
                        else -> error("Unexpected track: $id")
                    }
                }
                else -> error("Unexpected endpoint: ${uri.path}")
            }
        }).use { provider ->
            val candidates = provider.search(query, "蓝莲花 & 许巍", 8)
            check(candidates.map { it.remoteId } == listOf("1", "4"))
            with(candidates.first()) {
                check(source == LyricsSource.SODA && title == query.title && artists == query.artists)
                check(album == "今天" && durationMs == 270524L)
            }
            check(calls == mapOf("1" to 1, "2" to 1, "3" to 1, "4" to 1))
        }
    }

    private fun distinguishesEmptyResultsFromFailure() {
        SodaMusicProvider(http { """{"sugs":[]}""" }).use { provider ->
            check(provider.search(query, query.title).isEmpty())
        }
        for (body in listOf("", """{"status_info":{"status_code":3},"sugs":[]}""")) {
            SodaMusicProvider(http { body }).use { provider ->
                check(runCatching { provider.search(query, query.title) }.isFailure)
            }
        }
    }

    private fun fallsBackWhenSeoHasNoUsableLyrics() {
        SodaMusicProvider(http { uri ->
            when (uri.path) {
                "/luna/h5/seo_track" -> """{"lyric":{"content":"[1000,800]"}}"""
                "/qishui/share/track" -> """
                    <script>window._ROUTER_DATA = {"loaderData":{"track_page":{"audioWithLyricsOption":{
                      "lyrics":{"sentences":[{"startMs":1200,"endMs":2500,"words":[{"text":"这是一行歌词"}]}]}
                    }}}};</script>
                """.trimIndent()
                else -> error("Unexpected endpoint: ${uri.path}")
            }
        }).use { provider ->
            val candidate = dev.gaboron.spwlyrics.domain.LyricsCandidate(LyricsSource.SODA, "1", query.title, query.artists)
            val line = checkNotNull(provider.fetch(candidate)).lines.single()
            check(line.startMs == 1200L && line.endMs == 2500L && line.text == "这是一行歌词")
        }
    }

    private fun parameter(uri: URI, name: String): String {
        val value = uri.rawQuery.split('&').single { it.substringBefore('=') == name }.substringAfter('=')
        return URLDecoder.decode(value, UTF_8)
    }

    private fun http(get: (URI) -> String): ProviderHttp = object : ProviderHttp {
        override fun get(url: String, headers: Map<String, String>): String = get(URI.create(url))
        override fun postJson(url: String, body: String, headers: Map<String, String>): String = error("Unexpected POST")
        override fun postForm(url: String, values: Map<String, String>, headers: Map<String, String>): String = error("Unexpected POST")
    }
}

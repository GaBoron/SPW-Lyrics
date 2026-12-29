package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.LyricsOutputRouter
import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.codec.QrcCodec
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.JmxLyricsFooter
import dev.gaboron.spwlyrics.integration.JmxLyricsOutput
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.management.MBeanServerFactory
import java.util.concurrent.CountDownLatch
import javax.management.StandardMBean

internal object LyricsCreditChecks {
    private val track = TrackQuery("示例", listOf("歌手"), "", path = "/test/credit.flac", trackId = "42")

    fun run() {
        val qrc = """
            [0,1000]示例（电影主题曲） - 歌手 (Artist)(0,1000)
            [1000,1000]词：作者甲(1000,1000)
            [2000,1000]Composer: 作者乙(2000,1000)
            [3000,1000]作曲：作者乙(3000,1000)
            [4000,1000]和声：歌手乙 / 歌手丙(4000,1000)
            [5000,1000]鼓手：乐手甲(5000,1000)
            [6000,1000]Guitar: 乐手乙(6000,1000)
            [7000,1000]还有一行(7000,1000)
            [8000,1000]随后提到示例 - 歌手(8000,1000)
        """.trimIndent()
        val candidate = LyricsCandidate(LyricsSource.QQ, "credit", track.title, track.artists)
        val original = QrcCodec.parse(qrc, LyricsSource.QQ)
        val document = checkNotNull(LyricsContentFilter.clean(original, candidate))
        check(document.lines.map { it.text } == listOf("还有一行", "随后提到示例 - 歌手"))
        check(document.lines.first().words.single().startMs == 7_000L)
        check("作者" !in SpwLyricsEncoder.encode(document))
        val fields = listOf("作词" to "作者甲", "作曲" to "作者乙", "和声" to "歌手乙 / 歌手丙", "鼓" to "乐手甲", "吉他" to "乐手乙")
        check(LyricsContentFilter.creditFields(document) == fields)
        check(LyricsContentFilter.clean(document, candidate) == document)

        val server = MBeanServerFactory.newMBeanServer()
        val footer = TestFooter()
        server.registerMBean(StandardMBean(footer, FooterContract::class.java), JmxLyricsFooter.NAME)
        val worker = Executors.newSingleThreadScheduledExecutor()
        LyricsOutputRouter(JmxLyricsOutput(server), isCurrent = { it == track }, worker = worker).use { router ->
            router.render(track, document, delayMs = 0)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(footer.fields == fields)

            router.offer(track, document.copy(format = LyricsFormat.TTML, rawTtml = "<tt/>"), delayMs = 0)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(footer.fields.isEmpty())

            router.offer(track, document, delayMs = 0)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(footer.fields == fields)
            server.unregisterMBean(JmxLyricsFooter.NAME)
            val replacement = TestFooter(rejectOnce = true)
            server.registerMBean(StandardMBean(replacement, FooterContract::class.java), JmxLyricsFooter.NAME)
            check(replacement.submitted.await(5, TimeUnit.SECONDS))
            check(replacement.fields == fields)
            router.followHost(track)
            worker.submit {}.get(5, TimeUnit.SECONDS)
            check(replacement.fields.isEmpty())
        }
    }

    interface FooterContract {
        fun getProtocolVersion(): Int
        fun isActive(): Boolean
        fun submitFooter(id: String, name: String, trackId: String, path: String, keys: Array<String>, values: Array<String>): Boolean
        fun clearFooter(id: String, trackId: String, path: String): Boolean
    }

    private class TestFooter(private var rejectOnce: Boolean = false) : FooterContract {
        val submitted = CountDownLatch(1)
        var fields = emptyList<Pair<String, String>>()
            private set
        override fun getProtocolVersion() = 1
        override fun isActive() = true
        override fun submitFooter(id: String, name: String, trackId: String, path: String,
            keys: Array<String>, values: Array<String>): Boolean {
            if (id != "spw-lyrics" || name != "SPW Lyrics" || trackId != track.trackId || path != track.path) return false
            if (rejectOnce) {
                rejectOnce = false
                return false
            }
            fields = keys.zip(values)
            submitted.countDown()
            return true
        }
        override fun clearFooter(id: String, trackId: String, path: String): Boolean {
            if (id != "spw-lyrics" || trackId != track.trackId || path != track.path) return false
            fields = emptyList()
            return true
        }
    }
}

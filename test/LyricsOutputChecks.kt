package dev.gaboron.spwlyrics.regression

import dev.gaboron.spw.api.ExternalPlayback
import dev.gaboron.spwlyrics.application.LyricsOutputRouter
import dev.gaboron.spwlyrics.application.LyricsOutputSink
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.JmxLyricsOutput
import java.lang.management.ManagementFactory
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.openmbean.CompositeData

internal object LyricsOutputChecks {
    private val song = TrackQuery("One", listOf("Artist"), "", playbackUri = "test:one",
        playbackSessionId = "session", playbackTrackRevision = 1)
    private val next = song.copy(playbackTrackRevision = 2)
    private val lyrics = LyricsDocument(LyricsSource.QQ, LyricsFormat.LRC, listOf(LyricLine(text = "Line")))

    fun run() {
        rejectedExternalSubmission()
        independentRetries()
        rapidSwitch()
    }

    private fun rejectedExternalSubmission() {
        ExternalPlayback("test-retry").use { source ->
            source.publish(ExternalPlayback.Track(song.playbackUri, song.title, "Artist", "", "", 60_000),
                true, false, 500, 80, 1.0)
            val id = source.identity()
            val query = song.copy(playbackObjectName = id.endpoint(), playbackProvider = id.provider(),
                playbackSessionId = id.sessionId(), playbackTrackRevision = id.trackRevision())
            val server = ManagementFactory.getPlatformMBeanServer()
            val name = ObjectName(id.endpoint())
            fun received() = server.getAttribute(name, "Lyrics") as CompositeData?
            var submissions = 0
            val proxy = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MBeanServer::class.java)) { _, method, args ->
                if (method.name == "invoke" && args[0] == name && args[1] == "submitLyrics" && ++submissions == 2) {
                    false
                } else method.invoke(server, *args.orEmpty())
            } as MBeanServer
            val worker = Worker()
            LyricsOutputRouter(JmxLyricsOutput(proxy), { source.isCurrent(id) }, worker, worker::now).use { router ->
                router.offer(query, lyrics, 0)
                worker.sync()
                router.setDelay(query, 250)
                worker.sync()
                check(received()?.get("offsetMs") == 0L)
                worker.tick()
                worker.tick()
                check(received()?.get("offsetMs") == 250L && submissions == 3)
            }
            check(received() == null)
        }
    }

    private fun independentRetries() {
        val worker = Worker()
        val sink = Sink()
        var probeFails = false
        sink.reject = true
        LyricsOutputRouter(sink, {
            check(!probeFails)
            true
        }, worker, worker::now).use { router ->
            router.offer(song, lyrics, 0)
            worker.sync()
            check(sink.external == listOf(0) && sink.footer == listOf(true))
            worker.tick(499)
            check(sink.external.size == 1)
            probeFails = true
            worker.tick(1)
            check(router.currentSelection()?.query == song)
            probeFails = false
            sink.reject = false
            worker.tick(1)
            check(sink.external == listOf(0, 0) && sink.footer.size == 1)

            sink.footerGeneration++
            worker.tick()
            check(sink.footer.size == 2 && sink.external.size == 2)
            sink.reject = true
            router.setDelay(song, 10)
            worker.sync()
            repeat(10) { worker.tick() }
            check(sink.external == listOf(0, 0, 10, 10, 10, 10))
            check(sink.footer.size == 2)
            sink.reject = false
            sink.externalGeneration++
            worker.tick()
            worker.tick()
            check(sink.external.size == 7 && sink.footer.size == 2)

            sink.failClear = true
            router.withdraw(song)
            worker.sync()
            worker.tick()
            worker.tick()
            check(sink.external.takeLast(2) == listOf(null, null) && sink.external.size == 9)
            check(sink.footer == listOf(true, true, false))
        }
        check(sink.closed && sink.external.size == 9)
    }

    private fun rapidSwitch() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val footerReady = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val calls = mutableListOf<Pair<Long, Boolean>>()
        val sink = object : Sink() {
            override fun updateExternal(query: TrackQuery, document: LyricsDocument?, offsetMs: Int): Boolean {
                calls.add(query.playbackTrackRevision to (document != null))
                if (query == song && document != null) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                if (query == next && document != null) delivered.countDown()
                return true
            }

            override fun updateFooter(query: TrackQuery, fields: List<Pair<String, String>>): Boolean {
                if (query == next && fields.isNotEmpty()) footerReady.countDown()
                return true
            }
        }
        LyricsOutputRouter(sink, { true }).use { router ->
            try {
                router.offer(song, lyrics, 0)
                check(entered.await(5, TimeUnit.SECONDS))
                router.offer(song.copy(playbackTrackRevision = 3), lyrics, 0)
                router.offer(next, lyrics, 0)
                router.withdraw(song)
                check(footerReady.await(5, TimeUnit.SECONDS))
            } finally {
                release.countDown()
            }
            check(delivered.await(5, TimeUnit.SECONDS))
        }
        check(sink.closed)
        check(calls == listOf(1L to true, 1L to false, 2L to true, 2L to false))
    }

    private open class Sink : LyricsOutputSink {
        var externalGeneration = 1L
        var footerGeneration = 1L
        var reject = false
        var failClear = false
        var closed = false
        val external = mutableListOf<Int?>()
        val footer = mutableListOf<Boolean>()
        override fun externalConnection(query: TrackQuery) = externalGeneration
        override fun footerConnection(query: TrackQuery) = footerGeneration
        override fun footerFields(document: LyricsDocument?) =
            if (document == null) emptyList() else listOf("Role" to "Name")

        override fun updateFooter(query: TrackQuery, fields: List<Pair<String, String>>): Boolean {
            footer.add(fields.isNotEmpty())
            return true
        }

        override fun updateExternal(query: TrackQuery, document: LyricsDocument?, offsetMs: Int): Boolean {
            external.add(document?.let { offsetMs })
            if (document == null && failClear) {
                failClear = false
                error("Temporary clear failure")
            }
            return !reject
        }

        override fun close() {
            closed = true
        }
    }

    private class Worker : ScheduledThreadPoolExecutor(1) {
        private val polls = mutableListOf<Runnable>()
        private var millis = 0L
        fun now() = TimeUnit.MILLISECONDS.toNanos(millis)
        fun sync() = submit {}.get(5, TimeUnit.SECONDS)
        fun tick(elapsed: Long = 3000) {
            millis += elapsed
            polls.forEach { execute(it) }
            sync()
        }

        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit) =
            super.scheduleWithFixedDelay(command, 1, 1, TimeUnit.DAYS).also { polls.add(command) }
    }
}

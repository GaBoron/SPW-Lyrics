package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.CurrentLyricsSelection
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.CurrentLyricsBridge
import dev.gaboron.spwlyrics.integration.CurrentLyricsState
import dev.gaboron.spwlyrics.integration.EXTERNAL_SOURCE_OFFSET
import dev.gaboron.spwlyrics.integration.LocalApiAdapter
import io.github.gaboron.spwhooks.lyrics.HostPlaybackClock
import dev.gaboron.spwlyrics.localapi.LOCAL_API_DEFAULT_PORT
import dev.gaboron.spwlyrics.localapi.LocalApiAuth
import dev.gaboron.spwlyrics.localapi.LocalApiConfig
import dev.gaboron.spwlyrics.localapi.LocalApiHub
import dev.gaboron.spwlyrics.localapi.LocalApiJson
import dev.gaboron.spwlyrics.localapi.LocalApiLyrics
import dev.gaboron.spwlyrics.localapi.LocalApiPlaybackEvent
import dev.gaboron.spwlyrics.localapi.LocalApiPlaybackSample
import dev.gaboron.spwlyrics.localapi.LocalApiServer
import dev.gaboron.spwlyrics.localapi.LocalApiService
import dev.gaboron.spwlyrics.localapi.LocalApiSettingsStore
import dev.gaboron.spwlyrics.localapi.LocalApiSnapshot
import dev.gaboron.spwlyrics.localapi.LocalApiSourceSnapshot
import dev.gaboron.spwlyrics.localapi.LocalApiStateProvider
import dev.gaboron.spwlyrics.localapi.LocalApiStatus
import dev.gaboron.spwlyrics.localapi.LocalApiTrack
import dev.gaboron.spwlyrics.localapi.SseBackpressureQueue
import dev.gaboron.spwlyrics.localapi.SseClientSink
import dev.gaboron.spwlyrics.localapi.SseFrame
import dev.gaboron.spwlyrics.localapi.SseFrameKind
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.management.MBeanServerFactory
import javax.management.openmbean.CompositeData

object LocalApiChecks {
    @JvmStatic fun main(args: Array<String>) {
        run()
        println("LocalApiChecks passed")
    }

    fun run() {
        settingsStoreChecks()
        authChecks()
        backpressureQueueChecks()
        hubDiffChecks()
        subscribeTrackSwitchRaceChecks()
        lazyInitAndFaultIsolationChecks()
        tokenRotationRaceChecks()
        sseQueueOverflowCloseChecks()
        httpAndSseIntegrationChecks()
        jmxCompatibilityChecks()
    }

    private fun settingsStoreChecks() {
        val dir = Files.createTempDirectory("spw-localapi-settings-")
        try {
            val file = dir.resolve("本地歌词API.properties")
            val store = LocalApiSettingsStore(file)
            val first = store.loadOrInitialize()
            check(first.port == LOCAL_API_DEFAULT_PORT)
            check(LocalApiSettingsStore.isValidToken(first.token))
            check(first.token.length == 43)

            val reloaded = store.loadOrInitialize()
            check(reloaded == first)

            val updatedPort = store.savePort(48001)
            check(updatedPort.port == 48001 && updatedPort.token == first.token)

            val invalidRejected = runCatching { store.savePort(80) }.isFailure &&
                runCatching { store.savePort(70000) }.isFailure &&
                runCatching { store.savePort(1023) }.isFailure
            check(invalidRejected)

            val rotated = store.regenerateToken()
            check(rotated.port == 48001 && rotated.token != first.token)
            check(LocalApiSettingsStore.isValidToken(rotated.token))

            Files.writeString(file, "port=99999\ntoken=short\n", StandardCharsets.UTF_8)
            val recovered = store.loadOrInitialize()
            check(recovered.port == LOCAL_API_DEFAULT_PORT)
            check(LocalApiSettingsStore.isValidToken(recovered.token) && recovered.token != "short")
        } finally {
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    private fun authChecks() {
        val token = LocalApiSettingsStore.generateToken()
        val expected = token.toByteArray(StandardCharsets.UTF_8)
        check(LocalApiAuth.isValidHost(listOf("127.0.0.1:47831"), 47831))
        check(!LocalApiAuth.isValidHost(listOf("localhost:47831"), 47831))
        check(!LocalApiAuth.isValidHost(listOf("evil.example:47831"), 47831))
        check(!LocalApiAuth.isValidHost(emptyList(), 47831))
        check(!LocalApiAuth.isValidHost(listOf("127.0.0.1:47831", "127.0.0.1:47831"), 47831))

        check(LocalApiAuth.matches(expected, listOf("Bearer $token")))
        check(LocalApiAuth.matches(expected, listOf("bearer $token")))
        check(!LocalApiAuth.matches(expected, listOf("Bearer  $token")))
        check(!LocalApiAuth.matches(expected, listOf("Basic $token")))
        check(!LocalApiAuth.matches(expected, listOf("Bearer $token", "Bearer $token")))
        check(!LocalApiAuth.matches(expected, listOf("Bearer wrong")))
        check(!LocalApiAuth.matches(expected, emptyList()))
    }

    private fun backpressureQueueChecks() {
        val queue = SseBackpressureQueue(maxPendingFrames = 4, maxPendingBytes = 64)
        val retry = SseFrame(SseFrameKind.RETRY, "retry: 3000\n\n".toByteArray(StandardCharsets.UTF_8))
        check(queue.offer(retry, writing = true))
        check(queue.offer(SseFrame(SseFrameKind.HEARTBEAT, ": hb\n\n".toByteArray()), writing = true))
        check(queue.size == 1) // Heartbeat suppressed while backlog exists.

        val pb1 = SseFrame(SseFrameKind.PLAYBACK, "pb1".toByteArray())
        val pb2 = SseFrame(SseFrameKind.PLAYBACK, "pb2".toByteArray())
        check(queue.offer(pb1, writing = true))
        check(queue.offer(pb2, writing = true))
        check(queue.size == 2) // Consecutive playback deltas coalesce.

        val snap1 = SseFrame(SseFrameKind.SNAPSHOT, "snap1".toByteArray())
        val snap2 = SseFrame(SseFrameKind.SNAPSHOT, "snap2".toByteArray())
        check(queue.offer(snap1, writing = true))
        check(queue.offer(snap2, writing = true))
        check(queue.size == 2) // Snapshot supersedes older snapshots and playback deltas.
        check(queue.poll() == retry)
        check(queue.poll() == snap2)

        val oversized = SseFrame(SseFrameKind.SNAPSHOT, ByteArray(128) { 'x'.code.toByte() })
        check(!queue.offer(oversized, writing = true))
    }

    private fun hubDiffChecks() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val nowEpoch = AtomicLong(1_700_000_000_000L)
        val sourceRef = AtomicReference(
            LocalApiSourceSnapshot(
                sessionId = "s1",
                revision = 1L,
                trackRevision = 1L,
                trackKey = "k1",
                active = true,
                track = LocalApiTrack("Title", "Artist", listOf("Artist"), "Album", 200_000L),
                lyrics = LocalApiLyrics(true, "ready", false, "plugin", "AMLL", "AMLL TTML DB", "ttml", "<tt/>", "[00:01.000]hi", 100L, 100L, 0L),
            ),
        )
        val playbackRef = AtomicReference(
            LocalApiPlaybackSample("playing", true, 10_000L, 1.0, 200_000L, nowEpoch.get(), nowNanos.get()),
        )
        val provider = object : LocalApiStateProvider {
            override fun readSource(): LocalApiSourceSnapshot = sourceRef.get()
            override fun readPlayback(source: LocalApiSourceSnapshot): LocalApiPlaybackSample = playbackRef.get()
        }
        val token = LocalApiSettingsStore.generateToken()
        val auth = listOf("Bearer $token")
        val hub = LocalApiHub(
            stateProvider = provider,
            initialToken = token,
            initialTokenVersion = 1L,
            maxClients = 2,
            heartbeatIntervalNanos = 15_000_000_000L,
            nanoTime = { nowNanos.get() },
            epochMs = { nowEpoch.get() },
        )
        val frames = CopyOnWriteArrayList<SseFrame>()
        val sink = object : SseClientSink {
            override fun enqueue(frame: SseFrame): Boolean { frames.add(frame); return true }
            override fun checkTimeout(nowNanos: Long): Boolean = false
            override fun close(reason: String) {}
        }
        check(hub.subscribeAuthorized(auth, sink) == LocalApiHub.SubscribeResult.Subscribed)
        check(frames.size == 2 && frames[0].kind == SseFrameKind.RETRY && frames[1].kind == SseFrameKind.SNAPSHOT)

        // Small drift (< 250ms) emits nothing.
        nowNanos.addAndGet(1_000_000_000L)
        nowEpoch.addAndGet(1_000L)
        playbackRef.set(LocalApiPlaybackSample("playing", true, 11_120L, 1.0, 200_000L, nowEpoch.get(), nowNanos.get()))
        hub.pollOnce()
        check(frames.size == 2)

        // Drift >= 250ms emits lightweight playback event without ttml or spl.
        nowNanos.addAndGet(1_000_000_000L)
        nowEpoch.addAndGet(1_000L)
        playbackRef.set(LocalApiPlaybackSample("playing", true, 12_400L, 1.0, 200_000L, nowEpoch.get(), nowNanos.get()))
        hub.pollOnce()
        check(frames.size == 3 && frames.last().kind == SseFrameKind.PLAYBACK)
        val syncText = String(frames.last().bytes, StandardCharsets.UTF_8)
        check(!syncText.contains("\"ttml\"") && !syncText.contains("\"spl\""))
        val syncEvent = LocalApiJson.decodeFromString<LocalApiPlaybackEvent>(extractSseData(syncText))
        check(syncEvent.reason == "sync")

        // Large jump (>= 500ms) emits seek.
        nowNanos.addAndGet(1_000_000_000L)
        nowEpoch.addAndGet(1_000L)
        playbackRef.set(LocalApiPlaybackSample("playing", true, 40_000L, 1.0, 200_000L, nowEpoch.get(), nowNanos.get()))
        hub.pollOnce()
        val seekEvent = LocalApiJson.decodeFromString<LocalApiPlaybackEvent>(extractSseData(String(frames.last().bytes, StandardCharsets.UTF_8)))
        check(seekEvent.reason == "seek")

        // Pause and rate changes emit lightweight playback events.
        nowNanos.addAndGet(1_000_000_000L)
        nowEpoch.addAndGet(1_000L)
        playbackRef.set(LocalApiPlaybackSample("paused", false, 40_000L, 1.0, 200_000L, nowEpoch.get(), nowNanos.get()))
        hub.pollOnce()
        check(LocalApiJson.decodeFromString<LocalApiPlaybackEvent>(extractSseData(String(frames.last().bytes, StandardCharsets.UTF_8))).reason == "pause")

        nowNanos.addAndGet(1_000_000_000L)
        nowEpoch.addAndGet(1_000L)
        playbackRef.set(LocalApiPlaybackSample("paused", false, 40_000L, 1.5, 200_000L, nowEpoch.get(), nowNanos.get()))
        hub.pollOnce()
        check(LocalApiJson.decodeFromString<LocalApiPlaybackEvent>(extractSseData(String(frames.last().bytes, StandardCharsets.UTF_8))).reason == "rate")

        // Idle heartbeat after 15s.
        nowNanos.addAndGet(16_000_000_000L)
        nowEpoch.addAndGet(16_000L)
        playbackRef.set(LocalApiPlaybackSample("paused", false, 40_000L, 1.5, 200_000L, nowEpoch.get(), nowNanos.get()))
        hub.pollOnce()
        check(frames.last().kind == SseFrameKind.HEARTBEAT)

        // Track switch emits snapshot.
        sourceRef.set(sourceRef.get().copy(revision = 2L, trackRevision = 2L, trackKey = "k2"))
        hub.pollOnce()
        check(frames.last().kind == SseFrameKind.SNAPSHOT)

        // New subscriber connecting after a track switch and before pollOnce must not hide the update from existing clients.
        sourceRef.set(sourceRef.get().copy(revision = 3L, trackRevision = 3L, trackKey = "k3"))
        val framesB = CopyOnWriteArrayList<SseFrame>()
        val sinkB = object : SseClientSink {
            override fun enqueue(frame: SseFrame): Boolean { framesB.add(frame); return true }
            override fun checkTimeout(nowNanos: Long): Boolean = false
            override fun close(reason: String) {}
        }
        check(hub.subscribeAuthorized(auth, sinkB) == LocalApiHub.SubscribeResult.Subscribed)
        val initialB = LocalApiJson.decodeFromString<LocalApiSnapshot>(extractSseData(String(framesB.last().bytes, StandardCharsets.UTF_8)))
        check(initialB.revision == 3L && initialB.identity.trackKey == "k3")
        val framesBeforePoll = frames.size
        hub.pollOnce()
        check(frames.size == framesBeforePoll + 1 && frames.last().kind == SseFrameKind.SNAPSHOT)
        val switchedA = LocalApiJson.decodeFromString<LocalApiSnapshot>(extractSseData(String(frames.last().bytes, StandardCharsets.UTF_8)))
        check(switchedA.revision == 3L && switchedA.identity.trackKey == "k3")

        // When the last remaining slow client times out, pollOnce must both remove and actively close it.
        hub.unsubscribe(sink)
        hub.unsubscribe(sinkB)
        val closedReason = AtomicReference<String?>(null)
        val slowSink = object : SseClientSink {
            override fun enqueue(frame: SseFrame): Boolean = true
            override fun checkTimeout(nowNanos: Long): Boolean = true
            override fun close(reason: String) { closedReason.set(reason) }
        }
        check(hub.subscribeAuthorized(auth, slowSink) == LocalApiHub.SubscribeResult.Subscribed)
        check(hub.clientCount() == 1)
        hub.pollOnce()
        check(hub.clientCount() == 0)
        check(closedReason.get() == "SSE write timeout")
    }

    private fun subscribeTrackSwitchRaceChecks() {
        val nowNanos = AtomicLong(1_000_000_000L)
        val nowEpoch = AtomicLong(1_700_000_000_000L)
        val sourceRef = AtomicReference(
            LocalApiSourceSnapshot(
                sessionId = "s1",
                revision = 1L,
                trackRevision = 1L,
                trackKey = "k1",
                active = true,
                track = LocalApiTrack("Old Song", "Artist", listOf("Artist"), "Album", 200_000L),
                lyrics = LocalApiLyrics(true, "ready", false, "plugin", "AMLL", "AMLL TTML DB", "ttml", "<tt/>", "[00:01.000]hi", 0L, 0L, 0L),
            ),
        )
        val playbackRef = AtomicReference(
            LocalApiPlaybackSample("playing", true, 10_000L, 1.0, 200_000L, nowEpoch.get(), nowNanos.get()),
        )
        val provider = object : LocalApiStateProvider {
            override fun readSource(): LocalApiSourceSnapshot = sourceRef.get()
            override fun readPlayback(source: LocalApiSourceSnapshot): LocalApiPlaybackSample = playbackRef.get()
        }
        val token = LocalApiSettingsStore.generateToken()
        val auth = listOf("Bearer $token")
        val hub = LocalApiHub(
            stateProvider = provider,
            initialToken = token,
            initialTokenVersion = 1L,
            nanoTime = { nowNanos.get() },
            epochMs = { nowEpoch.get() },
        )

        // Simulate a track switch + pollOnce firing after subscribeAuthorized releases the hub lock
        // and before it enqueues the initial snapshot. The newer snapshot must arrive after the
        // initial snapshot rather than being overwritten by it.
        val frames = CopyOnWriteArrayList<SseFrame>()
        val triggered = AtomicBoolean(false)
        val sink = object : SseClientSink {
            override fun enqueue(frame: SseFrame): Boolean {
                frames.add(frame)
                if (frame.kind == SseFrameKind.RETRY && triggered.compareAndSet(false, true)) {
                    sourceRef.set(
                        sourceRef.get().copy(
                            revision = 2L,
                            trackRevision = 2L,
                            trackKey = "k2",
                            track = LocalApiTrack("New Song", "Artist", listOf("Artist"), "Album", 200_000L),
                        ),
                    )
                    val poller = Thread { hub.pollOnce() }
                    poller.start()
                    poller.join(5_000L)
                    check(!poller.isAlive) { "Concurrent pollOnce timed out during subscribeAuthorized" }
                }
                return true
            }

            override fun checkTimeout(nowNanos: Long): Boolean = false
            override fun close(reason: String) {}
        }

        check(hub.subscribeAuthorized(auth, sink) == LocalApiHub.SubscribeResult.Subscribed)
        check(frames.size == 3) { "Expected retry + old initial snapshot + new snapshot, got ${frames.size} frames" }
        check(frames[0].kind == SseFrameKind.RETRY)
        check(frames[1].kind == SseFrameKind.SNAPSHOT)
        check(frames[2].kind == SseFrameKind.SNAPSHOT)
        val firstSnap = LocalApiJson.decodeFromString<LocalApiSnapshot>(extractSseData(String(frames[1].bytes, StandardCharsets.UTF_8)))
        val lastSnap = LocalApiJson.decodeFromString<LocalApiSnapshot>(extractSseData(String(frames[2].bytes, StandardCharsets.UTF_8)))
        check(firstSnap.revision == 1L && firstSnap.identity.trackKey == "k1")
        check(lastSnap.revision == 2L && lastSnap.identity.trackKey == "k2" && lastSnap.track?.title == "New Song")

        // A follow-up pollOnce with no further state change emits nothing; the client is already on k2.
        hub.pollOnce()
        check(frames.size == 3)
    }

    private fun lazyInitAndFaultIsolationChecks() {
        val dir = Files.createTempDirectory("spw-localapi-lazy-")
        try {
            val disabledPath = dir.resolve("should-not-exist").resolve("本地歌词API.properties")
            val notifications = CopyOnWriteArrayList<String>()
            val dummyProvider = object : LocalApiStateProvider {
                override fun readSource() = LocalApiSourceSnapshot.stopped("s0", 0L, 0L)
                override fun readPlayback(source: LocalApiSourceSnapshot) =
                    LocalApiPlaybackSample("stopped", false, 0L, 1.0, 0L, System.currentTimeMillis(), System.nanoTime())
            }
            val disabledService = LocalApiService(
                store = LocalApiSettingsStore(disabledPath),
                stateProvider = dummyProvider,
                initialEnabled = false,
                persistEnabled = {},
                notify = { notifications.add(it) },
            )
            try {
                disabledService.startIfEnabled()
                check(!Files.exists(disabledPath))
                check(!Files.exists(disabledPath.parent))
                val ui = disabledService.uiState()
                check(!ui.configLoaded && ui.configError == null && ui.status == LocalApiStatus.Stopped)
            } finally {
                disabledService.close()
            }

            // A regular file blocking parent directory creation forces a deterministic store I/O error.
            val blocker = Files.createFile(dir.resolve("blocker"))
            val brokenPath = blocker.resolve("本地歌词API.properties")
            val failedService = LocalApiService(
                store = LocalApiSettingsStore(brokenPath),
                stateProvider = dummyProvider,
                initialEnabled = true,
                persistEnabled = {},
                notify = { notifications.add(it) },
            )
            try {
                failedService.startIfEnabled()
                val failedState = awaitCondition(3_000L) {
                    failedService.uiState().takeIf { it.status is LocalApiStatus.Failed && it.configError != null }
                }
                check(!failedState.configLoaded && failedState.status is LocalApiStatus.Failed)
                check(notifications.isNotEmpty())
            } finally {
                failedService.close()
            }
        } finally {
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    private fun tokenRotationRaceChecks() {
        val oldToken = LocalApiSettingsStore.generateToken()
        val newToken = LocalApiSettingsStore.generateToken()
        val provider = object : LocalApiStateProvider {
            override fun readSource() = LocalApiSourceSnapshot.stopped("race", 1L, 1L)
            override fun readPlayback(source: LocalApiSourceSnapshot) =
                LocalApiPlaybackSample("stopped", false, 0L, 1.0, 0L, System.currentTimeMillis(), System.nanoTime())
        }

        // Atomic version monotonicity + concurrent subscribeAuthorized vs rotateToken.
        repeat(20) {
            val hub = LocalApiHub(provider, initialToken = oldToken, initialTokenVersion = 1L, maxClients = 64)
            val subscribedSinks = CopyOnWriteArrayList<AtomicBoolean>()
            val pool = Executors.newFixedThreadPool(8)
            val start = CountDownLatch(1)
            val rotated = CountDownLatch(1)
            val workers = (0 until 6).map {
                pool.submit {
                    start.await(5, TimeUnit.SECONDS)
                    repeat(50) {
                        val closedFlag = AtomicBoolean(false)
                        val sink = object : SseClientSink {
                            override fun enqueue(frame: SseFrame): Boolean = !closedFlag.get()
                            override fun checkTimeout(nowNanos: Long): Boolean = false
                            override fun close(reason: String) { closedFlag.set(true) }
                        }
                        val res = hub.subscribeAuthorized(listOf("Bearer $oldToken"), sink)
                        if (res == LocalApiHub.SubscribeResult.Subscribed) {
                            subscribedSinks.add(closedFlag)
                        }
                    }
                }
            }
            val rotator = pool.submit {
                start.await(5, TimeUnit.SECONDS)
                Thread.yield()
                hub.rotateToken(newToken, version = 2L, disconnectExisting = true)
                // Stale version must be ignored and must never roll back to oldToken.
                hub.rotateToken(oldToken, version = 1L, disconnectExisting = true)
                rotated.countDown()
            }
            start.countDown()
            rotator.get(5, TimeUnit.SECONDS)
            workers.forEach { it.get(5, TimeUnit.SECONDS) }
            pool.shutdownNow()

            check(rotated.count == 0L)
            check(hub.currentTokenVersion() == 2L)
            check(hub.clientCount() == 0)
            check(subscribedSinks.all { it.get() })
            check(!hub.authorize(listOf("Bearer $oldToken")))
            check(hub.authorize(listOf("Bearer $newToken")))
        }

        // Rotation while candidate server is binding must not be reverted or bypassed by reconcile.
        val dir = Files.createTempDirectory("spw-localapi-reconcile-")
        try {
            val port = findFreePort()
            val store = LocalApiSettingsStore(dir.resolve("本地歌词API.properties"))
            val initial = store.savePort(port)
            val bindingStarted = CountDownLatch(1)
            val allowFinishBind = CountDownLatch(1)
            val factoryCalls = AtomicInteger(0)
            val service = LocalApiService(
                store = store,
                stateProvider = provider,
                initialEnabled = true,
                persistEnabled = {},
                notify = {},
                serverFactory = { cfg, version, stateProv ->
                    val call = factoryCalls.incrementAndGet()
                    val real = LocalApiServer(cfg, stateProv, version)
                    if (call == 1) {
                        bindingStarted.countDown()
                        check(allowFinishBind.await(5, TimeUnit.SECONDS))
                    }
                    real
                },
            )
            try {
                service.startIfEnabled()
                check(bindingStarted.await(5, TimeUnit.SECONDS))
                val rotated = service.regenerateToken().getOrThrow()
                check(rotated.token != initial.token)
                allowFinishBind.countDown()

                awaitCondition(3_000L) {
                    service.uiState().takeIf { it.status is LocalApiStatus.Running }
                }
                check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer ${initial.token}\r\nConnection: close\r\n\r\n").status == 401)
                check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer ${rotated.token}\r\nConnection: close\r\n\r\n").status == 200)

                // Re-running reconcile path must not revert the token, re-read disk, or kick a valid new-token subscriber.
                val configFile = dir.resolve("本地歌词API.properties")
                Files.move(configFile, dir.resolve("本地歌词API.properties.bak"))
                val sse = openSseSocket(port, rotated.token)
                try {
                    val reader = openSseBodyReader(sse)
                    check(readSseBlock(reader).contains("retry: 3000"))
                    check(readSseBlock(reader).contains("event: snapshot"))
                    service.setEnabled(false, persist = false)
                    awaitCondition(3_000L) {
                        service.uiState().takeIf { it.status == LocalApiStatus.Stopped }
                    }
                    service.setEnabled(true, persist = false)
                    awaitCondition(3_000L) {
                        service.uiState().takeIf { it.status is LocalApiStatus.Running }
                    }
                    check(!Files.exists(configFile))
                    check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer ${rotated.token}\r\nConnection: close\r\n\r\n").status == 200)
                    check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer ${initial.token}\r\nConnection: close\r\n\r\n").status == 401)
                } finally {
                    runCatching { sse.close() }
                }
            } finally {
                service.close()
            }
        } finally {
            runCatching { dir.toFile().deleteRecursively() }
        }
    }

    private fun sseQueueOverflowCloseChecks() {
        val port = findFreePort()
        val token = LocalApiSettingsStore.generateToken()
        val oversizedTtml = "<tt>" + "a".repeat(SseBackpressureQueue.MAX_PENDING_BYTES.toInt() + 1024) + "</tt>"
        val normalSource = LocalApiSourceSnapshot(
            sessionId = "overflow-s1",
            revision = 1L,
            trackRevision = 1L,
            trackKey = "k1",
            active = true,
            track = LocalApiTrack("Normal", "Artist", listOf("Artist"), "Album", 180_000L),
            lyrics = LocalApiLyrics(true, "ready", false, "plugin", "AMLL", "AMLL", "ttml", "<tt/>", "", 0L, 0L, 0L),
        )
        val oversizedSource = normalSource.copy(
            revision = 2L,
            trackRevision = 2L,
            trackKey = "k2",
            track = LocalApiTrack("Oversized", "Artist", listOf("Artist"), "Album", 180_000L),
            lyrics = normalSource.lyrics.copy(ttml = oversizedTtml),
        )
        val sourceRef = AtomicReference(normalSource)
        val provider = object : LocalApiStateProvider {
            override fun readSource(): LocalApiSourceSnapshot = sourceRef.get()
            override fun readPlayback(source: LocalApiSourceSnapshot): LocalApiPlaybackSample =
                LocalApiPlaybackSample("playing", true, 1_000L, 1.0, 180_000L, System.currentTimeMillis(), System.nanoTime())
        }
        val server = LocalApiServer(LocalApiConfig(port, token), provider)
        check(server.start() is LocalApiStatus.Running)
        try {
            // Case 1: Established idle SSE client overflows the 4 MiB queue cap with no pending write callback.
            val sseSocket = openSseSocket(port, token)
            try {
                sseSocket.soTimeout = 2_000
                val reader = openSseBodyReader(sseSocket)
                check(readSseBlock(reader).contains("retry: 3000"))
                check(readSseBlock(reader).contains("event: snapshot"))

                sourceRef.set(oversizedSource)
                server.notifyStateChanged()

                val terminated = try {
                    reader.readLine() == null
                } catch (_: SocketTimeoutException) {
                    false
                } catch (_: java.io.IOException) {
                    true
                }
                check(terminated) { "Expected SSE connection to close immediately after 4 MiB queue overflow" }
            } finally {
                runCatching { sseSocket.close() }
            }

            // Case 2: Initial snapshot itself exceeds 4 MiB; connection must close immediately instead of hanging.
            val initialOverflowSocket = openSseSocket(port, token)
            try {
                initialOverflowSocket.soTimeout = 2_000
                val terminated = try {
                    val reader = openSseBodyReader(initialOverflowSocket)
                    while (reader.readLine() != null) {
                        // Drain retry frame (if flushed) until EOF or transport abort.
                    }
                    true
                } catch (_: SocketTimeoutException) {
                    false
                } catch (_: java.io.IOException) {
                    true
                } catch (_: IllegalStateException) {
                    // Unexpected EOF while reading headers also proves the connection closed immediately.
                    true
                }
                check(terminated) { "Expected SSE connection to close immediately when initial snapshot exceeds 4 MiB" }
            } finally {
                runCatching { initialOverflowSocket.close() }
            }
        } finally {
            server.close()
        }
    }

    private fun <T : Any> awaitCondition(timeoutMs: Long, probe: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            probe()?.let { return it }
            Thread.sleep(20)
        }
        error("Timed out after ${timeoutMs}ms waiting for condition")
    }

    private fun httpAndSseIntegrationChecks() {
        val port = findFreePort()
        val token = LocalApiSettingsStore.generateToken()
        val rawTtml = """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body><div><p begin="00:01.000" end="00:03.000" ttm:agent="v1"><span begin="00:01.000" end="00:01.500">你</span><span begin="00:01.500" end="00:03.000">好</span><span ttm:role="x-translation">Hello</span><span ttm:role="x-roman">ni hao</span></p></div></body></tt>"""
        val queryA = TrackQuery(
            title = "Song A",
            artists = listOf("Artist One", "Artist Two"),
            album = "Album A",
            path = "C:\\Users\\secret\\Music\\songA.flac",
            durationMs = 180_000L,
            trackId = "internal-track-id-secret",
            playbackProvider = "",
            playbackUri = "",
        )
        val queryB = TrackQuery(
            title = "Song B",
            artists = listOf("Artist B"),
            album = "Album B",
            path = "/home/secret/songB.flac",
            durationMs = 200_000L,
            trackId = "file:///home/secret/songB.flac",
        )
        val docA = LyricsDocument(
            source = LyricsSource.AMLL,
            format = LyricsFormat.TTML,
            lines = listOf(
                LyricLine(
                    startMs = 1_000L,
                    endMs = 3_000L,
                    text = "你好",
                    words = listOf(LyricWord(1_000L, 1_500L, "你"), LyricWord(1_500L, 3_000L, "好")),
                    translation = "Hello",
                    romanization = "ni hao",
                    agent = "v1",
                ),
            ),
            metadata = mapOf(EXTERNAL_SOURCE_OFFSET to listOf("150")),
            rawTtml = rawTtml,
        )
        val instrumentalDoc = LyricsDocument(
            source = LyricsSource.QQ,
            format = LyricsFormat.LRC,
            lines = listOf(LyricLine(startMs = 0L, text = "纯音乐，请欣赏")),
        )
        val emptyDoc = LyricsDocument(
            source = LyricsSource.LOCAL,
            format = LyricsFormat.PLAIN,
            lines = emptyList(),
        )

        val currentQuery = AtomicReference<TrackQuery?>(queryA)
        val currentSelection = AtomicReference<CurrentLyricsSelection?>(
            CurrentLyricsSelection(queryA, docA, delayMs = 200, updating = true, trackGeneration = 1L, followingHost = false, embedded = false),
        )
        val playing = AtomicReference(true)
        val state = CurrentLyricsState(
            current = { currentQuery.get() },
            selection = { currentSelection.get() },
            original = { _, _ -> null },
        )
        val adapter = LocalApiAdapter(
            lyricsState = state,
            externalPlayback = { null },
            hostPlaying = { playing.get() },
            hostClock = HostPlaybackClock(),
        )
        adapter.onHostPositionUpdated(5_000L)

        val server = LocalApiServer(LocalApiConfig(port, token), adapter)
        val started = server.start()
        check(started is LocalApiStatus.Running && started.baseUrl == "http://127.0.0.1:$port")

        try {
            // Port conflict check while the first server is active.
            val conflicting = LocalApiServer(LocalApiConfig(port, token), adapter)
            val conflictStatus = conflicting.start()
            check(conflictStatus is LocalApiStatus.Failed && conflictStatus.kind == LocalApiStatus.FailureKind.PORT_IN_USE)
            conflicting.close()

            // Auth & security checks.
            check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n").status == 401)
            check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer wrong\r\nConnection: close\r\n\r\n").status == 401)
            check(rawHttp(port, "GET /v1/current?token=$token HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n").status == 400)
            check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: evil.example:$port\r\nAuthorization: Bearer $token\r\nConnection: close\r\n\r\n").status == 403)

            val optionsResp = rawHttp(port, "OPTIONS /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nOrigin: https://evil.example\r\nConnection: close\r\n\r\n")
            check(optionsResp.status == 405)
            check(optionsResp.headers.keys.none { it.equals("access-control-allow-origin", ignoreCase = true) })

            check(rawHttp(port, "POST /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").status == 405)
            check(rawHttp(port, "GET /v1/search HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nConnection: close\r\n\r\n").status == 404)
            check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello").status == 400)

            val hugeHeader = "X-Pad: " + "a".repeat(9000)
            check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\n$hugeHeader\r\nConnection: close\r\n\r\n").status == 431)

            // Snapshot contract + no path/ID leakage + single offset application.
            val currentResp = rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nConnection: close\r\n\r\n")
            check(currentResp.status == 200)
            check(currentResp.headers.keys.none { it.equals("access-control-allow-origin", ignoreCase = true) })
            check(!currentResp.body.contains("songA.flac") && !currentResp.body.contains("internal-track-id-secret") && !currentResp.body.contains("C:\\\\"))
            val snapA = LocalApiJson.decodeFromString<LocalApiSnapshot>(currentResp.body)
            check(snapA.protocolVersion == 1 && snapA.active && snapA.track?.title == "Song A")
            check(snapA.lyrics.available && snapA.lyrics.status == "ready" && snapA.lyrics.updating)
            check(snapA.lyrics.ttml == rawTtml)
            check(snapA.lyrics.spl.contains("[00:01.000]") && snapA.lyrics.spl.contains("<00:01.000>"))
            check(snapA.lyrics.offsetMs == 350L && snapA.lyrics.trackOffsetMs == 200L && snapA.lyrics.sourceOffsetMs == 150L)

            // Explicit instrumental, empty, loading, following_host, and stopped states.
            currentSelection.set(CurrentLyricsSelection(queryA, instrumentalDoc, 0, false, 1L, false, false))
            val instSnap = fetchSnapshot(port, token)
            check(!instSnap.lyrics.available && instSnap.lyrics.status == "instrumental" && instSnap.lyrics.ttml.isEmpty() && instSnap.lyrics.spl.isEmpty())

            currentSelection.set(CurrentLyricsSelection(queryA, emptyDoc, 0, false, 1L, false, false))
            val emptySnap = fetchSnapshot(port, token)
            check(!emptySnap.lyrics.available && emptySnap.lyrics.status == "empty" && emptySnap.lyrics.format == "empty")

            currentSelection.set(CurrentLyricsSelection(queryA, null, 0, true, 1L, false, false))
            val loadingSnap = fetchSnapshot(port, token)
            check(!loadingSnap.lyrics.available && loadingSnap.lyrics.status == "loading" && loadingSnap.lyrics.ttml.isEmpty())

            currentSelection.set(CurrentLyricsSelection(queryA, null, 0, false, 1L, true, false))
            val hostSnap = fetchSnapshot(port, token)
            check(!hostSnap.lyrics.available && hostSnap.lyrics.status == "following_host" && hostSnap.lyrics.ttml.isEmpty())

            // Restore song A before SSE checks.
            currentSelection.set(CurrentLyricsSelection(queryA, docA, 200, false, 1L, false, false))

            // Open primary SSE stream and check immediate retry + snapshot.
            val sseSocket = openSseSocket(port, token)
            try {
                val reader = openSseBodyReader(sseSocket)
                val retryEvent = readSseBlock(reader)
                check(retryEvent.contains("retry: 3000")) { "Expected retry frame, got: $retryEvent" }
                val initialBlock = readSseBlock(reader)
                check(initialBlock.contains("event: snapshot")) { "Expected initial snapshot, got: $initialBlock" }
                val initialSnap = LocalApiJson.decodeFromString<LocalApiSnapshot>(extractSseData(initialBlock))
                check(initialSnap.track?.title == "Song A" && initialSnap.lyrics.available)

                // A -> B -> A increments trackRevision each time.
                currentQuery.set(queryB)
                currentSelection.set(CurrentLyricsSelection(queryB, null, 0, false, 2L, false, false))
                server.notifyStateChanged()
                val snapB = LocalApiJson.decodeFromString<LocalApiSnapshot>(extractSseData(readSseBlock(reader)))
                check(snapB.track?.title == "Song B" && !snapB.lyrics.available && snapB.lyrics.status == "unavailable")
                check(snapB.trackRevision > initialSnap.trackRevision)

                currentQuery.set(queryA)
                currentSelection.set(CurrentLyricsSelection(queryA, docA, 0, false, 3L, false, false))
                server.notifyStateChanged()
                val snapA2 = LocalApiJson.decodeFromString<LocalApiSnapshot>(extractSseData(readSseBlock(reader)))
                check(snapA2.track?.title == "Song A" && snapA2.trackRevision > snapB.trackRevision)

                // Pause emits lightweight playback event without ttml/spl.
                playing.set(false)
                server.notifyStateChanged()
                val pauseBlock = readSseBlock(reader)
                check(pauseBlock.contains("event: playback") && !pauseBlock.contains("\"ttml\"") && !pauseBlock.contains("\"spl\""))
                val pauseEvent = LocalApiJson.decodeFromString<LocalApiPlaybackEvent>(extractSseData(pauseBlock))
                check(pauseEvent.reason == "pause" && !pauseEvent.playing)

                // Stopping playback emits snapshot with active=false and track=null.
                currentQuery.set(null)
                currentSelection.set(null)
                server.notifyStateChanged()
                val stopSnap = LocalApiJson.decodeFromString<LocalApiSnapshot>(extractSseData(readSseBlock(reader)))
                check(!stopSnap.active && stopSnap.track == null && !stopSnap.lyrics.available && stopSnap.playback.state == "stopped")

                // Max SSE clients = 8; 9th gets 429.
                val extraSockets = mutableListOf<Socket>()
                try {
                    repeat(7) {
                        val s = openSseSocket(port, token)
                        extraSockets.add(s)
                        val r = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                        check(r.readLine().contains("200"))
                    }
                    val ninth = rawHttp(port, "GET /v1/events HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nConnection: close\r\n\r\n")
                    check(ninth.status == 429)
                } finally {
                    extraSockets.forEach { runCatching { it.close() } }
                }

                // Token rotation disconnects existing SSE stream immediately and invalidates old token.
                val newToken = LocalApiSettingsStore.generateToken()
                server.updateToken(newToken, version = 2L, disconnectExisting = true)
                check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nConnection: close\r\n\r\n").status == 401)
                check(rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $newToken\r\nConnection: close\r\n\r\n").status == 200)
                val afterRotate = runCatching { reader.readLine() }.getOrNull()
                check(afterRotate == null)
            } finally {
                runCatching { sseSocket.close() }
            }
        } finally {
            server.close()
        }

        // Port must be released immediately after close().
        val rebound = LocalApiServer(LocalApiConfig(port, token), adapter)
        try {
            check(rebound.start() is LocalApiStatus.Running)
        } finally {
            rebound.close()
        }
    }

    private fun jmxCompatibilityChecks() {
        val mbeanServer = MBeanServerFactory.newMBeanServer()
        val query = TrackQuery("JMX Song", listOf("Artist"), "Album", path = "C:\\music\\jmx.flac", durationMs = 123_000L, trackId = "id-1")
        val instrumental = LyricsDocument(LyricsSource.QQ, LyricsFormat.LRC, listOf(LyricLine(0L, text = "纯音乐，请欣赏")))
        val state = CurrentLyricsState(
            current = { query },
            selection = { CurrentLyricsSelection(query, instrumental, 120, false, 1L, false, false) },
            original = { _, _ -> null },
        )
        val bridge = CurrentLyricsBridge(state, canOpenSearch = { false }, open = { _, _ -> }, match = { _, _ -> }, server = mbeanServer)
        bridge.start()
        try {
            check(mbeanServer.getAttribute(CurrentLyricsBridge.NAME, "ProtocolVersion") == 1)
            check(mbeanServer.getAttribute(CurrentLyricsBridge.NAME, "Active") == true)
            val data = mbeanServer.getAttribute(CurrentLyricsBridge.NAME, "Snapshot") as CompositeData
            check(data["sessionId"] == state.sessionId)
            check(data["path"] == "C:\\music\\jmx.flac")
            check(data["trackId"] == "id-1")
            // JMX preserves "empty" for instrumental lyrics.
            check(data["status"] == "empty")
            check(data["offsetMs"] == 120L)
            check((data["lines"] as Array<*>).isEmpty())

            val krcDoc = LyricsDocument(
                LyricsSource.KUGOU,
                LyricsFormat.KRC,
                listOf(
                    LyricLine(
                        startMs = 629L,
                        endMs = 2485L,
                        text = "멈춘 시간 속",
                        translation = "寻找在停滞的时间里",
                        romanization = "蒙村  西甘  嗖",
                        background = false,
                        agent = "v1",
                    ),
                ),
            )
            val krcState = CurrentLyricsState(
                current = { query },
                selection = { CurrentLyricsSelection(query, krcDoc, 0, false, 2L, false, false) },
                original = { _, _ -> null },
            )
            bridge.close()
            val krcBridge = CurrentLyricsBridge(krcState, canOpenSearch = { false }, open = { _, _ -> }, match = { _, _ -> }, server = mbeanServer)
            krcBridge.start()
            try {
                val krcData = mbeanServer.getAttribute(CurrentLyricsBridge.NAME, "Snapshot") as CompositeData
                val rows = krcData["lines"] as Array<*>
                check(rows.size == 1)
                val row = rows[0] as CompositeData
                check(row["startMs"] == 629L && row["endMs"] == 2485L)
                check(row["text"] == "멈춘 시간 속")
                check(row["translation"] == "寻找在停滞的时间里")
                check(row["romanization"] == "蒙村  西甘  嗖")
                check(row["background"] == false && row["agent"] == "v1")
            } finally {
                krcBridge.close()
            }
        } finally {
            bridge.close()
        }
    }

    private fun fetchSnapshot(port: Int, token: String): LocalApiSnapshot {
        val resp = rawHttp(port, "GET /v1/current HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nConnection: close\r\n\r\n")
        check(resp.status == 200)
        return Json.decodeFromString(LocalApiSnapshot.serializer(), resp.body)
    }

    private data class RawHttpResponse(val status: Int, val headers: Map<String, String>, val body: String)

    private fun rawHttp(port: Int, request: String): RawHttpResponse {
        Socket().use { socket ->
            socket.soTimeout = 4_000
            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            socket.getOutputStream().write(request.toByteArray(StandardCharsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val raw = socket.getInputStream().readAllBytes().toString(StandardCharsets.UTF_8)
            val split = raw.indexOf("\r\n\r\n")
            val head = if (split >= 0) raw.substring(0, split) else raw
            val body = if (split >= 0) raw.substring(split + 4) else ""
            val lines = head.split("\r\n")
            val status = lines.first().split(' ')[1].toInt()
            val headers = lines.drop(1).associate { line ->
                val idx = line.indexOf(':')
                line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
            }
            return RawHttpResponse(status, headers, body)
        }
    }

    private fun openSseSocket(port: Int, token: String): Socket = Socket().apply {
        soTimeout = 4_000
        connect(InetSocketAddress("127.0.0.1", port), 2_000)
        val req = "GET /v1/events HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\nAccept: text/event-stream\r\n\r\n"
        getOutputStream().write(req.toByteArray(StandardCharsets.ISO_8859_1))
        getOutputStream().flush()
    }

    private fun openSseBodyReader(socket: Socket): BufferedReader {
        val raw = socket.getInputStream()
        fun readAsciiLine(): String {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val b = raw.read()
                if (b == -1) error("Unexpected EOF while reading SSE headers")
                if (b == '\n'.code) break
                if (b != '\r'.code) bytes.write(b)
            }
            return bytes.toString(StandardCharsets.ISO_8859_1)
        }
        val statusLine = readAsciiLine()
        check(statusLine.contains("200")) { "Expected 200 SSE status, got: $statusLine" }
        var chunked = false
        while (true) {
            val header = readAsciiLine()
            if (header.isEmpty()) break
            if (header.lowercase().startsWith("transfer-encoding:") && header.lowercase().contains("chunked")) {
                chunked = true
            }
        }
        val decoded = if (chunked) ChunkedInputStream(raw) else raw
        return BufferedReader(InputStreamReader(decoded, StandardCharsets.UTF_8))
    }

    private class ChunkedInputStream(private val source: java.io.InputStream) : java.io.InputStream() {
        private var remaining = 0
        private var needChunkSeparator = false
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            val count = read(one, 0, 1)
            return if (count <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (finished) return -1
            if (remaining == 0) {
                // Jetty 12 writes the previous chunk's trailing CRLF right before the next chunk size.
                // Deferring separator consumption avoids blocking after the last byte of an idle SSE event.
                if (needChunkSeparator) {
                    val separator = readLine() ?: run { finished = true; return -1 }
                    check(separator.isEmpty()) { "Expected empty chunk separator, got: $separator" }
                    needChunkSeparator = false
                }
                val sizeLine = readLine() ?: run { finished = true; return -1 }
                val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16)
                    ?: error("Invalid chunk size: $sizeLine")
                if (chunkSize == 0) {
                    finished = true
                    return -1
                }
                remaining = chunkSize
            }
            val read = source.read(buffer, offset, minOf(length, remaining))
            if (read == -1) {
                finished = true
                return -1
            }
            remaining -= read
            if (remaining == 0) {
                needChunkSeparator = true
            }
            return read
        }

        private fun readLine(): String? {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val b = source.read()
                if (b == -1) return if (bytes.size() == 0) null else bytes.toString(StandardCharsets.ISO_8859_1)
                if (b == '\n'.code) break
                if (b != '\r'.code) bytes.write(b)
            }
            return bytes.toString(StandardCharsets.ISO_8859_1)
        }
    }

    private fun readSseBlock(reader: BufferedReader): String {
        val sb = StringBuilder()
        while (true) {
            val line = try {
                reader.readLine()
            } catch (timeout: SocketTimeoutException) {
                error("Timed out waiting for SSE block; partial=$sb")
            } ?: error("Unexpected EOF while reading SSE block; partial=$sb")
            if (line.isEmpty()) {
                if (sb.isNotEmpty()) return sb.toString()
                continue
            }
            sb.appendLine(line)
        }
    }

    private fun extractSseData(block: String): String =
        block.lineSequence()
            .filter { it.startsWith("data:") }
            .joinToString("\n") { it.removePrefix("data:").trimStart() }

    private fun findFreePort(): Int = ServerSocket().use { socket ->
        socket.bind(InetSocketAddress("127.0.0.1", 0))
        socket.localPort
    }
}

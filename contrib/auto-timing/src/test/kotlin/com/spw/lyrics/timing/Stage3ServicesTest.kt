package com.spw.lyrics.timing

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Stage3ServicesTest {
    @Test
    fun `draft store round-trips and timestamp shifting stays monotonic above zero`() {
        val dir = testScratchDir("draft-store")
        val store = DraftStore(dir.resolve("drafts"))
        val doc = AlignedLyricsDocument(
            headers = linkedMapOf("ti" to "Song"),
            lines = listOf(
                AlignedLyricsLine(
                    startMs = 200L,
                    endMs = 1000L,
                    cells = listOf(WordCell(200L, 600L, "你"), WordCell(600L, 1000L, "好")),
                    translations = listOf("Hello"),
                    confidence = 91f
                )
            ),
            overallConfidence = 91f,
            engineInfo = "MMS-FA (DirectML)"
        )
        val draft = StoredDraft(
            trackKey = "c:/music/song.flac",
            audioPath = "C:/Music/song.flac",
            title = "Song",
            artist = "Singer",
            effectiveOrigin = LyricsOrigin.SPL,
            document = doc,
            userOffsetMs = -50L
        )
        store.save(draft).getOrThrow()
        val loaded = store.load("c:/music/song.flac")
        assertNotNull(loaded)
        assertEquals(-50L, loaded.userOffsetMs)
        assertEquals(91f, loaded.document.overallConfidence)

        val shiftedDown = shiftDocumentTimestamps(loaded.document, -500L)
        assertEquals(0L, shiftedDown.lines[0].cells[0].startMs)
        assertEquals(100L, shiftedDown.lines[0].cells[0].endMs)
        assertTrue(shiftedDown.lines[0].cells[0].endMs <= shiftedDown.lines[0].cells[1].startMs)
    }

    @Test
    fun `batch job store normalizes interrupted RUNNING tasks back to QUEUED`() {
        val dir = testScratchDir("job-store")
        val jobFile = dir.resolve("batch_jobs.json")
        val store = BatchJobStore(jobFile)
        val items = listOf(
            BatchTrackItem(
                trackKey = "c:/a.flac",
                audioPath = "C:/a.flac",
                trackId = "1",
                title = "Track A",
                artist = "Artist",
                effectiveOrigin = LyricsOrigin.LRC,
                status = BatchItemStatus.RUNNING,
                stageText = "分离人声",
                progressPct = 35
            ),
            BatchTrackItem(
                trackKey = "c:/b.flac",
                audioPath = "C:/b.flac",
                trackId = "2",
                title = "Track B",
                artist = "Artist",
                effectiveOrigin = LyricsOrigin.SPL,
                status = BatchItemStatus.DRAFT_READY,
                overallConfidence = 90f
            )
        )
        store.save("batch-1", autoSaveHighConfidence = true, items = items).getOrThrow()

        val reloaded = store.load()
        assertEquals("batch-1", reloaded.batchId)
        assertTrue(reloaded.autoSaveHighConfidence)
        assertEquals(BatchItemStatus.QUEUED, reloaded.items[0].status)
        assertEquals(BatchItemStatus.DRAFT_READY, reloaded.items[1].status)
    }

    @Test
    fun `save service detects retrieval priority conflicts and handles deferred embedded writes`() {
        val dir = testScratchDir("save-service")
        val audioPath = dir.resolve("demo.flac")
        val lrcPath = dir.resolve("demo.lrc")
        Files.writeString(audioPath, "flac-stub", StandardCharsets.UTF_8)
        Files.writeString(lrcPath, "[00:01.00]旧行\n", StandardCharsets.UTF_8)

        val embeddedStore = HashMap<String, String>()
        val backupDir = dir.resolve("backups")
        val backupService = LyricsBackupService(
            baseDir = backupDir,
            embeddedReader = { p -> embeddedStore[p.toString()] },
            embeddedWriter = { p, txt ->
                embeddedStore[p.toString()] = txt
                Result.success("已写入内嵌")
            },
            reloader = {}
        )

        var unlocked = false
        val saver = LyricsSaveService(
            backupService = backupService,
            writeAccessChecker = { unlocked },
            embeddedWriter = { p, txt ->
                embeddedStore[p.toString()] = txt
                Result.success("已写入内嵌")
            },
            sidecarWriter = { p, txt ->
                Files.writeString(p, txt, StandardCharsets.UTF_8)
                Result.success(p)
            },
            reloader = { ReloadOutcome(false, "无需重载") }
        )

        val doc = AlignedLyricsDocument(
            lines = listOf(AlignedLyricsLine(1000L, 1800L, listOf(WordCell(1000L, 1800L, "词"))))
        )
        // 1. Locked audio triggers deferred commit cleanly
        val deferred = saver.saveAlignedTrack(
            audioPath = audioPath,
            alignedDoc = doc,
            format = LyricsExportFormat.EMBEDDED_SPL,
            retrievalOrder = listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED)
        ).getOrThrow()
        assertTrue(deferred.deferred)

        // 2. Unlocked write succeeds AND flags sibling .lrc priority conflict
        unlocked = true
        val saved = saver.saveAlignedTrack(
            audioPath = audioPath,
            alignedDoc = doc,
            format = LyricsExportFormat.EMBEDDED_SPL,
            retrievalOrder = listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED),
            batchId = "batch-test"
        ).getOrThrow()
        assertFalse(saved.deferred)
        assertNotNull(saved.conflict)
        assertEquals(LyricsOrigin.LRC, saved.conflict.conflictingOrigin)
        assertEquals(lrcPath, saved.conflict.conflictingPath)

        // 3. Archiving sidecar backs up and moves via stub recycle, and TTML has no native conflict
        assertNull(
            saver.detectPriorityConflict(audioPath, LyricsExportFormat.TTML, listOf(LyricsOrigin.SPL, LyricsOrigin.LRC))
        )
        val recycled = ArrayList<Path>()
        val archiveMsg = backupService.archiveSidecarToBackup(audioPath, lrcPath) { p ->
            recycled.add(p)
            Files.move(p, dir.resolve("trash-${p.fileName}"))
        }.getOrThrow()
        assertTrue(archiveMsg.contains("archive-"))
        assertEquals(listOf(lrcPath), recycled)
        assertFalse(Files.exists(lrcPath))

        // 4. Restore archive batch restores the old .lrc
        val archiveBatch = backupService.listBatches().first { it.batchId.startsWith("archive-") }
        backupService.restoreBatch(archiveBatch.batchId).getOrThrow()
        assertTrue(Files.isRegularFile(lrcPath))

        // 5. EMBEDDED_TTML writes via embeddedWriter and triggers sidecar priority conflict check
        val savedTtml = saver.saveAlignedTrack(
            audioPath = audioPath,
            alignedDoc = doc,
            format = LyricsExportFormat.EMBEDDED_TTML,
            retrievalOrder = listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED),
            batchId = "batch-ttml"
        ).getOrThrow()
        assertFalse(savedTtml.deferred)
        assertTrue(embeddedStore[audioPath.toString()]?.contains("xml:space=\"preserve\"") == true)
        assertNotNull(savedTtml.conflict)
    }

    @Test
    fun `pause and immediate resume during polling keeps both tracks and flushes the deferred commit`() {
        val dir = testScratchDir("batch-coord")
        val audio1 = dir.resolve("song1.flac")
        val audio2 = dir.resolve("song2.flac")
        Files.writeString(audio1, "audio1", StandardCharsets.UTF_8)
        Files.writeString(audio2, "audio2", StandardCharsets.UTF_8)
        Files.writeString(dir.resolve("song1.lrc"), "[00:01.00]第一句\n", StandardCharsets.UTF_8)
        Files.writeString(dir.resolve("song2.lrc"), "[00:01.00]第二句\n", StandardCharsets.UTF_8)

        val discovery = dir.resolve("worker.json")
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val token = "batch-test-tok"
        Files.writeString(
            discovery,
            JSONObject()
                .put("running", true)
                .put("host", "127.0.0.1")
                .put("port", server.localPort)
                .put("token", token)
                .put("device", "CPU")
                .toString(),
            StandardCharsets.UTF_8
        )

        val running = AtomicBoolean(true)
        val firstPoll = CountDownLatch(1)
        val releaseFirstPoll = CountDownLatch(1)
        val resumedPoll = CountDownLatch(1)
        val releaseResumedPoll = CountDownLatch(1)
        val stubThread = Thread {
            var taskSeq = 0
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val input = s.getInputStream()
                    val requestLine = readAsciiLine(input).orEmpty()
                    var contentLength = 0
                    while (true) {
                        val h = readAsciiLine(input) ?: break
                        if (h.isEmpty()) break
                        if (h.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLength > 0) input.readNBytes(contentLength)

                    val body = when {
                        requestLine.startsWith("GET /health ") ->
                            """{"status":"ok","version":"0.2.0","device":"CPU","busy":false}"""
                        requestLine.startsWith("POST /align ") -> {
                            taskSeq++
                            """{"taskId":"t$taskSeq","status":"queued","stage":"queued","progress":0}"""
                        }
                        requestLine.startsWith("GET /tasks/") -> {
                            if (taskSeq == 1) {
                                firstPoll.countDown()
                                releaseFirstPoll.await(5, TimeUnit.SECONDS)
                            } else if (taskSeq == 2) {
                                resumedPoll.countDown()
                                releaseResumedPoll.await(5, TimeUnit.SECONDS)
                            }
                            """{"taskId":"t","status":"done","stage":"done","progress":100,"overallConfidence":93.0,"engineInfo":"Stub (CPU)","document":{"headers":{},"lines":[{"startMs":1000,"endMs":1800,"cells":[{"startMs":1000,"endMs":1400,"text":"逐"},{"startMs":1400,"endMs":1800,"text":"字"}],"translations":[],"romanizations":[],"confidence":93.0,"isMetadataLine":false}],"overallConfidence":93.0,"engineInfo":"Stub (CPU)"}}"""
                        }
                        else -> """{"error":"not found"}"""
                    }
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    val code = if (requestLine.startsWith("POST /align ")) "202 Accepted" else "200 OK"
                    s.getOutputStream().write(
                        "HTTP/1.1 $code\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            .toByteArray(StandardCharsets.UTF_8)
                    )
                    s.getOutputStream().write(bytes)
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        val embeddedMap = HashMap<String, String>()
        var song2Unlocked = false
        val backupService = LyricsBackupService(
            baseDir = dir.resolve("backups"),
            embeddedReader = { p -> embeddedMap[p.toString()] },
            embeddedWriter = { p, txt -> embeddedMap[p.toString()] = txt; Result.success("写入内嵌") },
            reloader = {}
        )
        val saveService = LyricsSaveService(
            backupService = backupService,
            writeAccessChecker = { p -> PathRules.normalizePathKey(p.toString()) != PathRules.normalizePathKey(audio2.toString()) || song2Unlocked },
            embeddedWriter = { p, txt -> embeddedMap[p.toString()] = txt; Result.success("写入内嵌") },
            sidecarWriter = { p, txt -> Files.writeString(p, txt, StandardCharsets.UTF_8); Result.success(p) },
            reloader = { ReloadOutcome(false, "ok") }
        )

        val doneLatch = CountDownLatch(1)
        lateinit var coordinator: BatchAlignmentCoordinator
        coordinator = BatchAlignmentCoordinator(
            scanner = LibraryLyricsScanner(embeddedReader = object : EmbeddedLyricsReader {
                override fun read(audioPath: Path): String? = null
            }, cacheStore = ScanCacheStore(dir.resolve("scan_cache.json"))),
            workerClient = AlignmentWorkerClient(discovery),
            saveService = saveService,
            backupService = backupService,
            draftStore = DraftStore(dir.resolve("drafts")),
            jobStore = BatchJobStore(dir.resolve("batch_jobs.json")),
            onSnapshotChanged = { snap ->
                if (!snap.isRunning && snap.items.size == 2 && snap.items.all { it.status == BatchItemStatus.DRAFT_READY }) {
                    doneLatch.countDown()
                }
            }
        )

        try {
            val scanInputs = listOf(audio1, audio2).mapIndexed { idx, path ->
                TrackLyricsScanResult(
                    track = LibraryTrackInfo("id-$idx", "Song$idx", "Singer", "", path.toString(), 180_000L),
                    localPath = path.toString(),
                    extension = "flac",
                    isLocalWritable = true,
                    unwritableReason = null,
                    effectiveOrigin = LyricsOrigin.LRC,
                    effectiveCategory = LyricsCategory.LINE_SYNCED,
                    probes = emptyList(),
                    scannedAtEpochMs = 0L
                )
            }
            coordinator.startBatch(
                tracks = scanInputs,
                settingsProvider = { AlignmentSettings() },
                exportOptionProvider = { ExportFormatOption.EMBEDDED_SPL },
                retrievalOrderProvider = { listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED) },
                ensureWorkerReady = { Result.success(WorkerHealth(online = true, device = "CPU")) }
            )
            // Hold the original HTTP response until the replacement run owns the queue.
            assertTrue(firstPoll.await(5, TimeUnit.SECONDS))
            coordinator.pause()
            assertTrue(coordinator.currentSnapshot().items.all { it.status == BatchItemStatus.QUEUED })
            coordinator.resume(
                settingsProvider = { AlignmentSettings() },
                exportOptionProvider = { ExportFormatOption.EMBEDDED_SPL },
                retrievalOrderProvider = { listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED) },
                ensureWorkerReady = { Result.success(WorkerHealth(online = true, device = "CPU")) }
            )
            releaseFirstPoll.countDown()
            assertTrue(resumedPoll.await(5, TimeUnit.SECONDS))
            val resumed = coordinator.currentSnapshot()
            assertTrue(resumed.isRunning)
            assertEquals(BatchItemStatus.RUNNING, resumed.items[0].status)
            assertEquals(BatchItemStatus.QUEUED, resumed.items[1].status)
            releaseResumedPoll.countDown()
            assertTrue(doneLatch.await(8, TimeUnit.SECONDS))

            // Adjust offset on song1 draft
            val key1 = PathRules.normalizePathKey(audio1.toString())
            val key2 = PathRules.normalizePathKey(audio2.toString())
            val nudged = coordinator.adjustDraftOffset(key1, 50L)
            assertNotNull(nudged)
            assertEquals(50L, nudged.userOffsetMs)

            // The original choice must survive a restart, independent of the global SPL preference.
            val msg = coordinator.saveAllHighConfidenceDrafts(
                ExportFormatOption.EMBEDDED_TTML,
                listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED)
            )
            assertTrue(msg.contains("成功 1 首"))
            assertTrue(msg.contains("待切歌提交 1 首"))

            val afterSave = coordinator.currentSnapshot()
            assertEquals(BatchItemStatus.SAVED, afterSave.items.first { it.trackKey == key1 }.status)
            assertEquals(BatchItemStatus.DEFERRED_SAVE, afterSave.items.first { it.trackKey == key2 }.status)

            coordinator.dispose()
            coordinator = BatchAlignmentCoordinator(
                saveService = saveService,
                draftStore = DraftStore(dir.resolve("drafts")),
                jobStore = BatchJobStore(dir.resolve("batch_jobs.json"))
            )
            coordinator.initFromDisk()
            val order = listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED)
            assertEquals(0, coordinator.tryFlushDeferredCommits(order))
            assertEquals(LyricsExportFormat.EMBEDDED_TTML, coordinator.currentSnapshot().items.last().deferredFormat)
            song2Unlocked = true
            assertEquals(1, coordinator.tryFlushDeferredCommits(order))
            val saved = coordinator.currentSnapshot().items.first { it.trackKey == key2 }
            assertEquals(BatchItemStatus.SAVED, saved.status)
            assertNull(saved.deferredFormat)
            assertTrue(embeddedMap[audio2.toString()]?.contains("<tt ") == true)
            assertFalse(Files.exists(dir.resolve("song2.spl")))
        } finally {
            releaseFirstPoll.countDown()
            releaseResumedPoll.countDown()
            coordinator.dispose()
            running.set(false)
            runCatching { server.close() }
            stubThread.join(1000)
        }
    }

    @Test
    fun `legacy deferred saves require confirmation rather than guessing an output format`() {
        val dir = testScratchDir("legacy-deferred")
        val store = BatchJobStore(dir.resolve("jobs.json"))
        val item = BatchTrackItem(
            trackKey = "song", audioPath = dir.resolve("song.flac").toString(),
            trackId = "1", title = "Song", artist = "Artist", effectiveOrigin = LyricsOrigin.LRC,
            status = BatchItemStatus.DEFERRED_SAVE, savedMessage = "待切歌提交"
        )
        store.save("batch", false, listOf(item)).getOrThrow()
        val recovered = store.load().items.single()
        assertEquals(BatchItemStatus.DRAFT_READY, recovered.status)
        assertNull(recovered.deferredFormat)
        assertNull(recovered.savedMessage)
        assertTrue(recovered.errorMessage?.contains("格式") == true)
    }

    @Test
    fun `coordinator initFromDisk preserves host autoSave preference over stale job store flag`() {
        val dir = testScratchDir("coord-pref")
        val jobFile = dir.resolve("batch_jobs.json")
        val jobStore = BatchJobStore(jobFile)
        jobStore.save("batch-old", autoSaveHighConfidence = true, items = emptyList()).getOrThrow()

        val coord = BatchAlignmentCoordinator(
            draftStore = DraftStore(dir.resolve("drafts")),
            jobStore = jobStore
        )
        // Host preference sets autoSaveHighConfidence = false before initFromDisk runs
        coord.setAutoSaveHighConfidence(false, persist = false)
        coord.initFromDisk()
        assertFalse(coord.currentSnapshot().autoSaveHighConfidence)
        coord.dispose()
    }

    @Test
    fun `backup service returns earliest clean line-synced backup for track and preview registry supports updateLyrics`() {
        val dir = testScratchDir("backup-clean-reuse")
        val audioPath = dir.resolve("airplane.flac")
        Files.writeString(audioPath, "audio", StandardCharsets.UTF_8)

        var embeddedText = "[00:05.00]第一句歌词\n[00:10.00]第二句歌词\n"
        val backupService = LyricsBackupService(
            baseDir = dir.resolve("backups"),
            embeddedReader = { embeddedText }
        )

        // First backup saves the clean original line-synced lyrics
        backupService.backupBeforeWrite(
            audioPath = audioPath,
            format = LyricsExportFormat.EMBEDDED_SPL,
            targetPath = audioPath,
            batchId = "batch-100"
        ).getOrThrow()

        // Simulate overwriting with noisy word-synced lyrics, then creating a second backup
        embeddedText = "[00:05.000]<00:05.000>第<00:05.200>一<00:05.400>句<00:05.600>\n[00:10.000]<00:10.000>第<00:10.200>二<00:10.400>句<00:10.600>\n"
        Thread.sleep(10L)
        backupService.backupBeforeWrite(
            audioPath = audioPath,
            format = LyricsExportFormat.EMBEDDED_SPL,
            targetPath = audioPath,
            batchId = "batch-200"
        ).getOrThrow()

        val found = backupService.findOriginalCleanLyricsForTrack(audioPath)
        assertNotNull(found)
        assertEquals("batch-100", found.first)
        assertTrue(found.second.contains("[00:05.00]第一句歌词"))

        // Verify PlaybackTimingExtension delegates updateLyrics + onBeforeLoadLyrics + onPositionUpdated
        val ext = LyricsTimingPlaybackExtension()
        PlaybackBridgeRegistry.clearPreview()
        PlaybackBridgeRegistry.setPreview(audioPath, "[00:05.000]试<00:05.500>听<00:06.000>")
        assertFalse(PlaybackBridgeRegistry.hostPreviewInjected)

        val item = com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem(
            title = "Airplane",
            artist = "JJ",
            album = "",
            albumArtist = "",
            path = audioPath.toString()
        )
        assertEquals("[00:05.000]试<00:05.500>听<00:06.000>", ext.updateLyrics(item))
        assertTrue(PlaybackBridgeRegistry.hostPreviewInjected)
        assertEquals("[00:05.000]试<00:05.500>听<00:06.000>", ext.onBeforeLoadLyrics(item))

        var lastPos = -1L
        PlaybackBridgeRegistry.onPositionUpdated = { pos -> lastPos = pos }
        ext.onPositionUpdated(4321L)
        assertEquals(4321L, lastPos)

        PlaybackBridgeRegistry.onPositionUpdated = null
        PlaybackBridgeRegistry.clearPreview()
    }

    @Test
    fun `backup service deduplicates batch items, restores earliest clean snapshot across duplicate manifests, and supports per-track restore and recycle`() {
        val dir = testScratchDir("backup-dedup-restore")
        val audio1 = dir.resolve("airplane.flac")
        val audio2 = dir.resolve("passive.mp3")
        Files.writeString(audio1, "a1", StandardCharsets.UTF_8)
        Files.writeString(audio2, "a2", StandardCharsets.UTF_8)

        val cleanLine1 = "[00:05.00]好久不见\n[00:10.00]飞得好近\n"
        val noisyWord1 = "[00:05.000]好<00:05.200>久<00:05.400>不<00:05.600>见<00:05.800>\n[00:10.000]飞<00:10.200>得<00:10.400>好<00:10.600>近<00:10.800>\n"
        val cleanLine2 = "[00:12.00]我可以\n[00:15.00]陪你去\n"

        val embedded = hashMapOf(
            audio1.toString() to cleanLine1,
            audio2.toString() to cleanLine2
        )
        var lockAudio2 = false
        val backupDir = dir.resolve("backups")
        val svc = LyricsBackupService(
            baseDir = backupDir,
            embeddedReader = { p -> embedded[p.toString()] },
            embeddedWriter = { p, txt ->
                if (lockAudio2 && p == audio2) {
                    Result.failure(IllegalStateException("文件正被占用（正在播放中）"))
                } else {
                    embedded[p.toString()] = txt
                    Result.success("ok")
                }
            },
            reloader = {}
        )

        // 1. In the same batchId, backupBeforeWrite ignores duplicate calls so original clean snapshot isn't overwritten
        svc.backupBeforeWrite(audio1, LyricsExportFormat.EMBEDDED_SPL, audio1, batchId = "b-dedup").getOrThrow()
        embedded[audio1.toString()] = noisyWord1
        svc.backupBeforeWrite(audio1, LyricsExportFormat.EMBEDDED_SPL, audio1, batchId = "b-dedup").getOrThrow()
        val dedupManifest = JSONObject(Files.readString(backupDir.resolve("b-dedup/manifest.json"), StandardCharsets.UTF_8))
        assertEquals(1, dedupManifest.getJSONArray("items").length())

        // 2. Reproduce legacy duplicate-entry manifest (Entry 0 = clean LINE_SYNCED, Entry 1 = WORD_SYNCED, Entry 2 = audio2)
        val legacyDir = backupDir.resolve("b-legacy")
        Files.createDirectories(legacyDir)
        Files.writeString(legacyDir.resolve("0.txt"), cleanLine1, StandardCharsets.UTF_8)
        Files.writeString(legacyDir.resolve("1.txt"), noisyWord1, StandardCharsets.UTF_8)
        Files.writeString(legacyDir.resolve("2.txt"), cleanLine2, StandardCharsets.UTF_8)
        val legacyItems = JSONArray()
            .put(JSONObject().put("audioPath", audio1.toString()).put("formatLabel", "内嵌").put("targetType", "embedded").put("targetPath", audio1.toString()).put("existedBefore", true).put("backupFile", "0.txt"))
            .put(JSONObject().put("audioPath", audio1.toString()).put("formatLabel", "内嵌").put("targetType", "embedded").put("targetPath", audio1.toString()).put("existedBefore", true).put("backupFile", "1.txt"))
            .put(JSONObject().put("audioPath", audio2.toString()).put("formatLabel", "内嵌").put("targetType", "embedded").put("targetPath", audio2.toString()).put("existedBefore", true).put("backupFile", "2.txt"))
        Files.writeString(
            legacyDir.resolve("manifest.json"),
            JSONObject().put("schemaVersion", 1).put("batchId", "b-legacy").put("createdAt", 1000L).put("items", legacyItems).toString(),
            StandardCharsets.UTF_8
        )

        // Overwrite both tracks with noisy lyrics, lock audio2, and run restoreBatch("b-legacy")
        embedded[audio1.toString()] = noisyWord1
        embedded[audio2.toString()] = noisyWord1
        lockAudio2 = true
        val batchRestoreMsg = svc.restoreBatch("b-legacy").getOrThrow()
        // audio1 must restore to cleanLine1 (Entry 0), NOT noisyWord1 (Entry 1), and audio2 lock must NOT abort audio1
        assertEquals(cleanLine1, embedded[audio1.toString()])
        assertTrue(batchRestoreMsg.contains("还原 1 项"))
        assertTrue(batchRestoreMsg.contains("passive.mp3"))

        // 3. Per-track restoreTrackToOriginal restores audio2 alone once unlocked
        lockAudio2 = false
        val tracksSummary = svc.listBackedUpTracks()
        assertEquals(2, tracksSummary.size)
        assertEquals("原始逐行", tracksSummary.first { it.audioPath == audio2.toString() }.earliestOriginLabel)
        val trackMsg = svc.restoreTrackToOriginal(audio2).getOrThrow()
        assertEquals(cleanLine2, embedded[audio2.toString()])
        assertTrue(trackMsg.contains("还原为原始歌词"))

        // 4. listBatches deduplicates target count and deleteBatchToRecycleBin recycles cleanly
        val legacySummary = svc.listBatches().first { it.batchId == "b-legacy" }
        assertEquals(2, legacySummary.itemCount)

        val recycled = ArrayList<Path>()
        svc.deleteBatchToRecycleBin("b-legacy") { p -> recycled.add(p) }.getOrThrow()
        assertEquals(listOf(legacyDir), recycled)
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString(StandardCharsets.US_ASCII)
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString(StandardCharsets.US_ASCII)
    }
}

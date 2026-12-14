package com.spw.lyrics.timing

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal interface EmbeddedLyricsReader {
    fun read(audioPath: Path): String?
}

internal object DefaultEmbeddedLyricsReader : EmbeddedLyricsReader {
    override fun read(audioPath: Path): String? = SpwLyricsTagBridge.readEmbeddedLyrics(audioPath)
}

internal data class LibraryScanSummary(
    val results: List<TrackLyricsScanResult>,
    val retrievalOrder: List<LyricsOrigin>,
    val durationMs: Long,
    val cacheHits: Int,
    val cacheWarning: String?
)

/**
 * 多源曲库歌词扫描器与 5 分类器（纯 JVM 服务层，严禁引用 Compose 或 Swing）。
 * 使用固定后台线程池（≤4 线程）并发探测 .spl / .lrc / 内嵌歌词，支持指纹增量缓存与取消。
 */
internal class LibraryLyricsScanner(
    private val embeddedReader: EmbeddedLyricsReader = DefaultEmbeddedLyricsReader,
    private val cacheStore: ScanCacheStore = ScanCacheStore()
) {
    fun scan(
        tracks: List<LibraryTrackInfo>,
        retrievalOrder: List<LyricsOrigin>,
        executor: ExecutorService,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        forceRefresh: Boolean = false,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): LibraryScanSummary {
        val startedNs = System.nanoTime()
        val cacheLoad = cacheStore.loadAll()
        val cachedMap = if (forceRefresh) emptyMap() else cacheLoad.entries
        val total = tracks.size
        if (total == 0) {
            return LibraryScanSummary(emptyList(), retrievalOrder, 0L, 0, cacheLoad.warning)
        }

        val completed = AtomicInteger(0)
        val cacheHits = AtomicInteger(0)
        val callables = tracks.map { track ->
            Callable {
                if (cancelFlag.get() || Thread.currentThread().isInterrupted) {
                    return@Callable null
                }
                val result = scanSingleTrack(track, retrievalOrder, cachedMap, cacheHits)
                val done = completed.incrementAndGet()
                if (done == total || done % 20 == 0) {
                    onProgress(done, total)
                }
                result
            }
        }

        val futures = callables.map { executor.submit(it) }
        val results = ArrayList<TrackLyricsScanResult>(total)
        val updatedCache = HashMap<String, CachedTrackScanEntry>(total)

        for (future in futures) {
            if (cancelFlag.get()) {
                future.cancel(false)
                continue
            }
            val item = runCatching { future.get() }.getOrNull() ?: continue
            results += item.first
            item.second?.let { entry ->
                updatedCache[PathRules.normalizePathKey(item.first.track.rawPath)] = entry
            }
        }

        if (!cancelFlag.get() && cacheLoad.writable && updatedCache.isNotEmpty()) {
            runCatching { cacheStore.saveAll(updatedCache) }
                .onFailure { TimingLog.warn("保存扫描缓存失败", it) }
        }

        val durationMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
        return LibraryScanSummary(
            results = results,
            retrievalOrder = retrievalOrder,
            durationMs = durationMs,
            cacheHits = cacheHits.get(),
            cacheWarning = cacheLoad.warning
        )
    }

    private fun scanSingleTrack(
        track: LibraryTrackInfo,
        retrievalOrder: List<LyricsOrigin>,
        cachedMap: Map<String, CachedTrackScanEntry>,
        cacheHits: AtomicInteger
    ): Pair<TrackLyricsScanResult, CachedTrackScanEntry?> {
        val resolved = PathRules.resolveLocalAudioPath(track.rawPath)
        if (resolved.isFailure) {
            val reason = resolved.exceptionOrNull()?.message ?: "非本地可写音轨"
            return TrackLyricsScanResult(
                track = track,
                localPath = PathRules.toDisplayFsPath(track.rawPath),
                extension = PathRules.extensionOf(track.rawPath),
                isLocalWritable = false,
                unwritableReason = reason,
                effectiveOrigin = null,
                effectiveCategory = LyricsCategory.NO_LYRICS,
                probes = emptyList(),
                scannedAtEpochMs = System.currentTimeMillis()
            ) to null
        }

        val audioPath = resolved.getOrThrow()
        val ext = PathRules.extensionOf(audioPath.toString())
        val audioFp = fileFingerprint(audioPath)
        if (audioFp == null) {
            return TrackLyricsScanResult(
                track = track,
                localPath = audioPath.toString(),
                extension = ext,
                isLocalWritable = false,
                unwritableReason = "本地音频文件不存在或不可访问",
                effectiveOrigin = null,
                effectiveCategory = LyricsCategory.NO_LYRICS,
                probes = emptyList(),
                scannedAtEpochMs = System.currentTimeMillis()
            ) to null
        }

        val splPath = PathRules.siblingWithExtension(audioPath, "spl")
        val lrcPath = PathRules.siblingWithExtension(audioPath, "lrc")
        val splFp = fileFingerprint(splPath) ?: "-"
        val lrcFp = fileFingerprint(lrcPath) ?: "-"
        val combinedFp = "$audioFp|$splFp|$lrcFp"
        val cacheKey = PathRules.normalizePathKey(track.rawPath)

        val cached = cachedMap[cacheKey]
        val probes: List<SourceLyricsProbe>
        val scannedAt: Long
        if (cached != null && cached.fingerprint == combinedFp) {
            cacheHits.incrementAndGet()
            probes = cached.probes
            scannedAt = cached.scannedAtEpochMs
        } else {
            probes = probeAllSources(audioPath, splPath, lrcPath)
            scannedAt = System.currentTimeMillis()
        }

        val (effectiveOrigin, effectiveCategory) = selectEffectiveSource(probes, retrievalOrder)
        val scanResult = TrackLyricsScanResult(
            track = track,
            localPath = audioPath.toString(),
            extension = ext,
            isLocalWritable = true,
            unwritableReason = null,
            effectiveOrigin = effectiveOrigin,
            effectiveCategory = effectiveCategory,
            probes = probes,
            scannedAtEpochMs = scannedAt
        )
        return scanResult to CachedTrackScanEntry(combinedFp, probes, scannedAt)
    }

    private fun probeAllSources(audioPath: Path, splPath: Path, lrcPath: Path): List<SourceLyricsProbe> {
        val list = ArrayList<SourceLyricsProbe>(3)
        if (PathRules.isOrdinaryExistingFile(splPath)) {
            runCatching { TextCharsetDetector.readFile(splPath) }.getOrNull()?.let { decoded ->
                val cls = LyricsClassifier.classify(decoded.text)
                list += SourceLyricsProbe(
                    origin = LyricsOrigin.SPL,
                    category = cls.category,
                    singingLineCount = cls.singingGroupCount,
                    wordSyncedLineCount = cls.wordSyncedGroupCount,
                    sourcePath = splPath.toString(),
                    charsetName = decoded.charsetName,
                    previewSnippet = buildSnippet(decoded.text)
                )
            }
        }
        if (PathRules.isOrdinaryExistingFile(lrcPath)) {
            runCatching { TextCharsetDetector.readFile(lrcPath) }.getOrNull()?.let { decoded ->
                val cls = LyricsClassifier.classify(decoded.text)
                list += SourceLyricsProbe(
                    origin = LyricsOrigin.LRC,
                    category = cls.category,
                    singingLineCount = cls.singingGroupCount,
                    wordSyncedLineCount = cls.wordSyncedGroupCount,
                    sourcePath = lrcPath.toString(),
                    charsetName = decoded.charsetName,
                    previewSnippet = buildSnippet(decoded.text)
                )
            }
        }
        val embedded = runCatching { embeddedReader.read(audioPath) }.getOrNull()
        if (!embedded.isNullOrBlank()) {
            val cls = LyricsClassifier.classify(embedded)
            list += SourceLyricsProbe(
                origin = LyricsOrigin.EMBEDDED,
                category = cls.category,
                singingLineCount = cls.singingGroupCount,
                wordSyncedLineCount = cls.wordSyncedGroupCount,
                sourcePath = audioPath.toString(),
                charsetName = "TAG",
                previewSnippet = buildSnippet(embedded)
            )
        }
        return list
    }

    /** 按 SPW 宿主检索顺序选择有效歌词来源。 */
    internal fun selectEffectiveSource(
        probes: List<SourceLyricsProbe>,
        retrievalOrder: List<LyricsOrigin>
    ): Pair<LyricsOrigin?, LyricsCategory> {
        for (origin in retrievalOrder) {
            val hit = probes.firstOrNull { it.origin == origin && it.category != LyricsCategory.NO_LYRICS }
            if (hit != null) {
                return hit.origin to hit.category
            }
        }
        val any = probes.firstOrNull { it.category != LyricsCategory.NO_LYRICS }
        return if (any != null) any.origin to any.category else null to LyricsCategory.NO_LYRICS
    }

    fun readSourceLyricsText(result: TrackLyricsScanResult, origin: LyricsOrigin?): String? {
        val targetOrigin = origin ?: result.effectiveOrigin ?: return null
        val audioPath = Path.of(result.localPath)
        return when (targetOrigin) {
            LyricsOrigin.SPL -> {
                val p = PathRules.siblingWithExtension(audioPath, "spl")
                if (PathRules.isOrdinaryExistingFile(p)) TextCharsetDetector.readFile(p).text else null
            }
            LyricsOrigin.LRC -> {
                val p = PathRules.siblingWithExtension(audioPath, "lrc")
                if (PathRules.isOrdinaryExistingFile(p)) TextCharsetDetector.readFile(p).text else null
            }
            LyricsOrigin.EMBEDDED -> embeddedReader.read(audioPath)
        }
    }

    private fun fileFingerprint(path: Path): String? = try {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isRegularFile || attrs.isSymbolicLink) null
        else "${attrs.size()}:${attrs.lastModifiedTime().toMillis()}"
    } catch (_: Exception) {
        null
    }

    private fun buildSnippet(raw: String): String =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("[ti:", true) && !it.startsWith("[ar:", true) }
            .take(2)
            .joinToString(" / ")
            .take(90)
}

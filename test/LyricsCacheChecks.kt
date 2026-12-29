package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.codec.KrcCodec
import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.confirmedAbsent
import dev.gaboron.spwlyrics.integration.stableLibrary
import dev.gaboron.spwlyrics.storage.CachedLyrics
import dev.gaboron.spwlyrics.storage.FileLyricsCache
import dev.gaboron.spwlyrics.storage.InspectedCacheFile
import dev.gaboron.spwlyrics.storage.LyricsCacheMaintenance
import dev.gaboron.spwlyrics.storage.LyricsCacheRecord
import dev.gaboron.spwlyrics.storage.ManualOverride
import dev.gaboron.spwlyrics.storage.ReadableCacheLayout
import dev.gaboron.spwlyrics.storage.cacheJson
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object LyricsCacheChecks {
    private val fresh = CachedLyrics(LyricsDocument(LyricsSource.QQ, LyricsFormat.LRC, listOf(LyricLine(text = "fresh"))),
        encoded = "fresh", savedAtEpochMs = System.currentTimeMillis())
    private val expired = fresh.copy(savedAtEpochMs = 1)

    fun run() {
        val root = Files.createTempDirectory("spw-cache-check")
        try {
            val music = Files.createDirectory(root.resolve("music"))
            val cacheRoot = root.resolve("cache-main")
            val track = TrackQuery("Song", listOf("Singer"), "Album",
                path = music.resolve("song.flac").toString(), trackId = "one")
            val layout = ReadableCacheLayout(cacheRoot)
            layout.prepare()
            val file = layout.lyrics(track)
            val cache = FileLyricsCache(cacheRoot)
            cache.putOverride(track, ManualOverride(local = true))
            cache.putLyrics(track, expired)
            val library = listOf(track)
            check(!stableLibrary(library, emptyList()))
            check(!stableLibrary(library, listOf(track.copy(path = ""))))
            check(stableLibrary(library, library))
            repeat(2) { cache.maintain(library, { error("library member") }, { emptySet() }) }
            check(Files.exists(file) && cache.getLyrics(track) == null)
            val reopened = FileLyricsCache(cacheRoot)
            fun scan(current: TrackQuery?, playing: Boolean = false, found: TrackQuery? = current) {
                val tracks = listOfNotNull(current)
                reopened.maintain(tracks, { origin ->
                    confirmedAbsent(origin, tracks.associateBy { it.trackId }) { found }
                }, { if (playing) setOf(track.key) else emptySet() })
            }
            val offline = Files.move(music, root.resolve("offline"))
            scan(null)
            check(Files.exists(file))
            Files.move(offline, music)
            scan(null, found = track)
            check(Files.exists(file))
            scan(null, playing = true)
            check(Files.exists(file))
            val renamed = track.copy(title = "New", path = music.resolve("new.flac").toString())
            scan(renamed)
            check(Files.notExists(file))
            reopened.putLyrics(renamed, fresh)
            scan(null)
            check(Files.notExists(layout.lyrics(renamed)) && reopened.getLyrics(renamed) == null)
            check(reopened.getOverride(track)?.local == true)
            temporaryAndConcurrent(cacheRoot, track, layout)
            val disk = root.resolve("cache")
            roundTrips(disk, track)
            upgradesAndCollisions(disk, track)
            manualOverrideStoreAndMigration(root.resolve("override-store"), track)
            maintenanceErrorIsolationAndReuse(root.resolve("maintenance-isolation"), track)
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun roundTrips(root: Path, track: TrackQuery) {
        val cache = FileLyricsCache(root)
        val path = ReadableCacheLayout(root).lyrics(track)
        check(path.fileName.toString() == "Song-Singer-${track.key.take(7)}.json")
        val longName = ReadableCacheLayout(root).lyrics(track.copy(title = "字".repeat(80), artists = listOf("声".repeat(80))))
        check(longName.fileName.toString().toByteArray().size <= 230)
        val krc = KrcCodec.parse("[100,500]<0,150,0>A<200,300,0>B", LyricsSource.KUGOU)
        val rich = krc.copy(lines = listOf(
            krc.lines.single().copy(translation = "翻译", romanization = "a  b", agent = "演唱者"),
            LyricLine(100, null, "  和声  ", background = true, agent = "第二声部"),
            LyricLine(600, null, ""),
        ))
        val raw = """<tt xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:tts="http://www.w3.org/ns/ttml#styling">
            <body><div><p>作词：示例</p><p begin="1s" end="2s" ttm:agent="v2"><span begin="1s" end="2s">字</span><span ttm:role="x-rt" tts:ruby="text">zi</span><span ttm:role="x-bg">声</span></p></div></body></tt>"""
        val candidate = LyricsCandidate(LyricsSource.APPLE, "id", track.title, track.artists)
        val native = checkNotNull(LyricsContentFilter.clean(TtmlCodec().parse(raw, candidate.source), candidate))
            .copy(metadata = mapOf("source_url" to listOf("https://lrc.red/s/USAAA2600001")))
        check(native.lines.size == 2 && native.lines.last().background && native.lines.last().startMs == null)
        val line = LyricsDocument(LyricsSource.NETEASE, LyricsFormat.LRC, listOf(LyricLine(125, null, "行")))
        for (doc in listOf(fresh.document, line, rich, native)) {
            val value = fresh.copy(document = doc, encoded = SpwLyricsEncoder.preencode(doc),
                candidate = candidate.copy(source = doc.source), selectionKey = "selected")
            cache.putLyrics(track, value)
            val text = Files.readString(path)
            check(text.startsWith("{\n  \"version\"") && "\"lines\":" !in text && "\"words\":" !in text)
            val json = Json.parseToJsonElement(text).jsonObject
            check(json.getValue("track").jsonObject.getValue("key").jsonPrimitive.content == track.key)
            val lyrics = json.getValue("lyrics").jsonObject
            if (doc === native) check(lyrics.getValue("ttml").jsonPrimitive.content == raw)
            for (format in listOf("elrc", "spl")) {
                val output = lyrics.getValue(format)
                check((output == JsonNull) == (doc === fresh.document || doc === native))
                if (doc === rich) check("<00:00.300>B" in output.jsonPrimitive.content)
                if (doc === line) check(output.jsonPrimitive.content == "[00:00.125]行")
            }
            val hit = checkNotNull(FileLyricsCache(root).getLyrics(track))
            check(hit.document == doc && hit.encoded == value.encoded)
            check(hit.candidate == value.candidate && hit.selectionKey == value.selectionKey)
        }
    }

    private fun upgradesAndCollisions(root: Path, track: TrackQuery) {
        val layout = ReadableCacheLayout(root)
        val file = layout.lyrics(track)
        val current = Files.readString(file)
        val cache = FileLyricsCache(root)
        cache.putOverride(track, ManualOverride(local = true))
        val obsolete = listOf(
            root.resolve("AMLL 索引/index.jsonl"),
            root.resolve("AMLL 索引/raw-lyrics-index.jsonl"),
            root.resolve("AMLL 索引/extra.txt"),
            root.resolve("LunaBeat 索引/index.json"),
            root.resolve("LunaBeat 索引/revision.txt"),
            root.resolve("LrcShare 目录/catalog.json"),
            root.resolve("index.jsonl"),
            root.resolve("stray-dir/old.json"),
            cache.indexDirectory("AMLL").resolve("index.jsonl"),
            cache.indexDirectory("LegacyProvider").resolve("data.json"),
            root.resolve("索引/stray.json"),
            root.parent.resolve("amll/amll-index.jsonl"),
            file.resolveSibling("外部歌词 [123456789abc].json"),
            file.resolveSibling("old - uri [0123456789ab].json"),
            file.resolveSibling("nested/bad.json"),
        )
        val keep = listOf(
            cache.indexDirectory("AMLL").resolve("raw-lyrics-index.jsonl"),
            cache.indexDirectory("LunaBeat").resolve("index.json"),
            cache.indexDirectory("LunaBeat").resolve("revision.txt"),
            cache.indexDirectory("LrcShare").resolve("catalog.json"),
            root.resolve("宿主Hook.properties"),
            root.parent.resolve("歌词延迟/song.json"),
            root.parent.resolve("song.ttml"),
            root.parent.resolve("amll/other.jsonl"),
        )
        for (path in obsolete + keep) {
            Files.createDirectories(path.parent)
            Files.writeString(path, "fixture")
        }
        for (invalid in listOf(
            current.replaceFirst("\"version\"", "\"missing\""),
            current.replaceFirst("\"conversionVersion\": 1", "\"conversionVersion\": 0"),
            current.replaceFirst(Regex("\"version\": [0-9]+"), "\"version\": 1"),
            current.replaceFirst(Regex("\"version\": [0-9]+"), "\"version\": 999"),
            """{"modelVersion":6,"document":{}}""",
        )) {
            Files.writeString(file, invalid)
            check(FileLyricsCache(root).getLyrics(track) == null)
            cache.purgeObsolete()
            check(Files.notExists(file))
        }
        check(obsolete.all { Files.notExists(it) } && keep.all { Files.readString(it) == "fixture" })
        check(Files.notExists(root.resolve("AMLL 索引")))
        check(Files.notExists(root.resolve("LunaBeat 索引")))
        check(Files.notExists(root.resolve("LrcShare 目录")))
        check(Files.notExists(root.resolve("stray-dir")))
        check(Files.notExists(cache.indexDirectory("LegacyProvider")))
        check(Files.notExists(file.resolveSibling("nested")))
        check(FileLyricsCache(root).getOverride(track)?.local == true)

        // Simulate another full identity occupying the same short name.
        val other = current.replace(track.key, track.key.take(7) + "0".repeat(57))
        Files.writeString(file, other)
        check(cache.getLyrics(track) == null)
        repeat(2) { cache.putLyrics(track, fresh) }
        val second = layout.lyrics(track, 2)
        check(Files.exists(second) && Files.notExists(layout.lyrics(track, 3)))
        val inconsistent = fresh.document.copy(lines = listOf(
            LyricLine(0, 500, "A", listOf(LyricWord(0, 500, "B"))),
        ))
        cache.putLyrics(track, fresh.copy(document = inconsistent))
        check(cache.getLyrics(track)?.document == inconsistent)
        Files.writeString(second.resolveSibling(second.fileName.toString() + "123.tmp"), "{")
        check(FileLyricsCache(root).getLyrics(track)?.document == fresh.document)
        cache.removeLyrics(track)
        check(Files.notExists(second) && Files.readString(file) == other)

        val external = track.copy(title = "a/b", playbackProvider = "Service", playbackUri = "test:stable")
        val legacy = root.resolve("手动匹配/Service - test_stable [${external.key.take(12)}].json")
        Files.createDirectories(legacy.parent)
        Files.writeString(legacy, """{"local":true,"modelVersion":2}""")
        cache.purgeObsolete()
        // Unresolved external legacy file must be preserved rather than discarded.
        check(Files.isRegularFile(legacy))
        check(FileLyricsCache(root).getOverride(external)?.local == true)
        // Once confirmed by full identity, it is imported into 手动匹配.json and the legacy directory is cleaned up.
        check(Files.notExists(legacy) && Files.notExists(root.resolve("手动匹配")))
        check(Files.isRegularFile(root.resolve("手动匹配.json")))
        cache.putLyrics(external, fresh)
        check(FileLyricsCache(root).getLyrics(external.copy(title = "changed"))?.document == fresh.document)
    }

    private fun manualOverrideStoreAndMigration(root: Path, baseTrack: TrackQuery) {
        val cache = FileLyricsCache(root)
        val layout = ReadableCacheLayout(root)
        // Verify outdated 缓存说明.txt is refreshed on prepare().
        Files.createDirectories(root)
        val instructions = root.resolve("缓存说明.txt")
        Files.writeString(instructions, "old instructions")
        cache.prepare()
        val updatedInstructions = Files.readString(instructions)
        check("手动匹配.json" in updatedInstructions && "索引" in updatedInstructions && "宿主Hook.properties" in updatedInstructions)
        check(Files.notExists(root.resolve("手动匹配")))

        // Prepare legacy manual overrides: local song (known via lyrics cache), saved local lock (known via library),
        // and an unresolvable record whose full identity is not yet known.
        val cachedSong = baseTrack.copy(title = "Cached Song", artists = listOf("Artist A"), path = "C:/music/a.flac", trackId = "a")
        val librarySong = baseTrack.copy(title = "Library Song", artists = listOf("Artist B"), path = "C:/music/b.flac", trackId = "b")
        val unknownSong = baseTrack.copy(title = "Unknown Song", artists = listOf("Artist C"), path = "C:/music/c.flac", trackId = "c")
        val savedLockQuery = TrackQuery("", emptyList(), "", path = librarySong.path)

        val candidate = LyricsCandidate(
            source = LyricsSource.NETEASE,
            remoteId = "123456",
            title = cachedSong.title,
            artists = cachedSong.artists,
            album = cachedSong.album,
            durationMs = 200_000,
            context = mapOf("k" to "v"),
        )
        val richOverride = ManualOverride(
            local = false,
            source = LyricsSource.NETEASE,
            candidate = candidate,
            parts = setOf(LyricsPart.ORIGINAL, LyricsPart.TRANSLATION),
            romanizationFirst = true,
        )
        val savedLockOverride = ManualOverride(local = true, sidecarExtension = "ttml")
        val unknownOverride = ManualOverride(local = true)

        cache.putLyrics(cachedSong, fresh)
        val legacyDir = Files.createDirectories(root.resolve("手动匹配"))
        val cachedLegacyFile = legacyDir.resolve(layout.legacyLocalOverrideName(cachedSong.title, cachedSong.artists, cachedSong.key))
        val savedLegacyFile = legacyDir.resolve(layout.legacyLocalOverrideName("", emptyList(), savedLockQuery.key))
        val unknownLegacyFile = legacyDir.resolve(layout.legacyLocalOverrideName(unknownSong.title, unknownSong.artists, unknownSong.key))
        val json = Json { encodeDefaults = true }
        Files.writeString(cachedLegacyFile, json.encodeToString(richOverride))
        Files.writeString(savedLegacyFile, json.encodeToString(savedLockOverride))
        Files.writeString(unknownLegacyFile, json.encodeToString(unknownOverride))

        // Startup import resolves cachedSong from lyrics cache, while keeping librarySong & unknownSong untouched.
        cache.purgeObsolete()
        check(Files.notExists(cachedLegacyFile))
        check(Files.isRegularFile(savedLegacyFile))
        check(Files.isRegularFile(unknownLegacyFile))
        check(Files.isDirectory(legacyDir))
        check(FileLyricsCache(root).getOverride(cachedSong) == richOverride)

        // Library maintenance resolves savedLockQuery from library, still preserving unknownSong.
        cache.maintain(listOf(librarySong), { true }, { emptySet() }, limitBytes = 0)
        check(Files.notExists(savedLegacyFile))
        check(Files.isRegularFile(unknownLegacyFile))
        check(FileLyricsCache(root).getSelection(librarySong) == savedLockOverride)
        // Manual overrides survive cache expiry and size-cap cleanup.
        check(FileLyricsCache(root).getOverride(cachedSong) == richOverride)

        // Verify stored JSON is indexed by full 64-char SHA-256 track key.
        val storeJson = Json.parseToJsonElement(Files.readString(root.resolve("手动匹配.json"))).jsonObject
        val records = storeJson.getValue("records").jsonObject
        check(cachedSong.key in records && savedLockQuery.key in records && unknownSong.key !in records)

        // Resolving the last legacy record on access imports it and removes the empty 手动匹配 directory.
        check(FileLyricsCache(root).getOverride(unknownSong) == unknownOverride)
        check(Files.notExists(unknownLegacyFile) && Files.notExists(legacyDir))

        // Concurrent atomic writes must not lose updates.
        val concurrentCache = FileLyricsCache(root)
        val pool = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(1)
        val tracks = (1..16).map { i ->
            baseTrack.copy(title = "Concurrent $i", path = "C:/music/c$i.flac", trackId = "c$i")
        }
        try {
            val futures = tracks.mapIndexed { i, q ->
                pool.submit {
                    check(latch.await(5, TimeUnit.SECONDS))
                    concurrentCache.putOverride(
                        q,
                        ManualOverride(
                            local = false,
                            source = LyricsSource.QQ,
                            candidate = candidate.copy(source = LyricsSource.QQ, remoteId = "id-$i", title = q.title),
                        ),
                    )
                }
            }
            latch.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        val reopened = FileLyricsCache(root)
        for ((i, q) in tracks.withIndex()) {
            val stored = checkNotNull(reopened.getOverride(q)) { "Missing concurrent override for $i" }
            check(stored.candidate?.remoteId == "id-$i")
        }
        reopened.removeOverride(tracks.first())
        check(FileLyricsCache(root).getOverride(tracks.first()) == null)
        check(FileLyricsCache(root).getOverride(tracks.last())?.candidate?.remoteId == "id-15")
    }

    private fun temporaryAndConcurrent(root: Path, track: TrackQuery, layout: ReadableCacheLayout) {
        val cache = FileLyricsCache(root)
        val external = track.copy(playbackUri = "service:1")
        val old = layout.lyrics(external)
        val corrupted = Files.writeString(layout.lyrics(track), "{")
        val recent = Files.createTempFile(old.parent, old.fileName.toString(), ".tmp")
        val stale = Files.createTempFile(old.parent, old.fileName.toString(), ".tmp")
        Files.setLastModifiedTime(stale, FileTime.from(Instant.now().minus(Duration.ofDays(2))))
        val nonConforming = Files.writeString(old.parent.resolve("notes.json"), "drop")
        val externalTarget = Files.writeString(root.parent.resolve("outside-target.json"), "keep")
        val link = layout.lyrics(track.copy(title = "link"))
        val linked = runCatching { Files.createSymbolicLink(link, externalTarget) }.isSuccess
        val flat = Files.writeString(root.resolve("lyrics-" + track.key + ".json"), "{}")
        cache.putLyrics(external, expired)
        cache.maintain(emptyList(), { true }, { emptySet() })
        check(listOf(old, corrupted, stale, flat, nonConforming).all { Files.notExists(it) })
        check(Files.exists(recent) && Files.readString(externalTarget) == "keep")
        if (linked) check(Files.isSymbolicLink(link))
        cache.putLyrics(track, expired)
        cache.maintain(emptyList(), {
            CompletableFuture.runAsync {
                cache.putLyrics(track, fresh)
                check(cache.getLyrics(track)?.encoded == "fresh")
            }.get(5, TimeUnit.SECONDS)
            true
        }, { emptySet() })
        check(FileLyricsCache(root).getLyrics(track)?.encoded == "fresh")
        cache.putLyrics(external, fresh)
        cache.maintain(emptyList(), { true }, { setOf(external.key) }, limitBytes = 0)
        check(Files.exists(old) && Files.notExists(layout.lyrics(track)))
        cache.maintain(emptyList(), { true }, { emptySet() }, limitBytes = 0)
        check(Files.notExists(old))
    }

    private fun maintenanceErrorIsolationAndReuse(root: Path, baseTrack: TrackQuery) {
        val cache = FileLyricsCache(root)
        val layout = ReadableCacheLayout(root)
        val lockedReadTrack = baseTrack.copy(title = "LockedRead", path = "C:/music/locked-read.flac", trackId = "lr")
        val lockedDeleteTrack = baseTrack.copy(title = "LockedDelete", path = "C:/music/locked-delete.flac", trackId = "ld")
        val removableTrack = baseTrack.copy(title = "Removable", path = "C:/music/removable.flac", trackId = "rm")
        val syncedTrack = baseTrack.copy(title = "Synced", path = "C:/music/synced.flac", trackId = "sy")
        val needsOriginTrack = baseTrack.copy(title = "NeedsOrigin", path = "C:/music/needs-origin.flac", trackId = "no")

        cache.putLyrics(lockedReadTrack, expired)
        cache.putLyrics(lockedDeleteTrack, expired)
        cache.putLyrics(removableTrack, expired)
        cache.putLyrics(syncedTrack, fresh)
        cache.putLyrics(needsOriginTrack, fresh)

        val lockedReadPath = layout.lyrics(lockedReadTrack)
        val lockedDeletePath = layout.lyrics(lockedDeleteTrack)
        val removablePath = layout.lyrics(removableTrack)
        val syncedPath = layout.lyrics(syncedTrack)
        val needsOriginPath = layout.lyrics(needsOriginTrack)

        // 1. Single-file IO errors on read or delete must not stop maintenance of healthy files.
        val inspected = ConcurrentHashMap<Path, InspectedCacheFile>()
        val now = Instant.now()
        LyricsCacheMaintenance(
            root = root,
            now = now,
            ttl = Duration.ofDays(30),
            limitBytes = 128L * 1024 * 1024,
            removed = { true },
            inspected = inspected,
            readRecord = { path ->
                if (path == lockedReadPath) throw AccessDeniedException(path.toString())
                LyricsCacheRecord.read(path)
            },
        ).run(mapOf(syncedTrack.key to syncedTrack, needsOriginTrack.key to needsOriginTrack)) { file, update ->
            if (file.path == lockedDeletePath) throw IOException("simulated lock")
            if (update != null) {
                val tmp = Files.createTempFile(file.path.parent, file.path.fileName.toString(), ".tmp")
                Files.writeString(tmp, cacheJson.encodeToString(update))
                Files.move(tmp, file.path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.deleteIfExists(file.path)
            }
            true
        }
        check(Files.exists(lockedReadPath))
        check(Files.exists(lockedDeletePath))
        check(Files.notExists(removablePath))
        check(Files.exists(syncedPath))
        check(Files.exists(needsOriginPath))

        // 2. Startup purge followed by library sync must reuse validated metadata without re-reading unchanged JSON.
        val reuseRoot = root.resolveSibling("maintenance-reuse")
        val reuseCache = FileLyricsCache(reuseRoot)
        val reuseLayout = ReadableCacheLayout(reuseRoot)
        val trackA = baseTrack.copy(title = "TrackA", path = "C:/music/a.flac", trackId = "ta")
        val trackB = baseTrack.copy(title = "TrackB", path = "C:/music/b.flac", trackId = "tb")
        reuseCache.putLyrics(trackA, fresh)
        reuseCache.putLyrics(trackB, fresh)
        val pathA = reuseLayout.lyrics(trackA)
        val pathB = reuseLayout.lyrics(trackB)

        val reuseInspected = ConcurrentHashMap<Path, InspectedCacheFile>()
        val readPaths = mutableListOf<Path>()
        fun runSweep(members: Map<String, TrackQuery>?) {
            LyricsCacheMaintenance(
                root = reuseRoot,
                now = now,
                ttl = Duration.ofDays(30),
                limitBytes = 128L * 1024 * 1024,
                removed = { false },
                inspected = reuseInspected,
                readRecord = { path ->
                    readPaths.add(path)
                    LyricsCacheRecord.read(path)
                },
            ).run(members) { file, update ->
                if (update != null) {
                    val tmp = Files.createTempFile(file.path.parent, file.path.fileName.toString(), ".tmp")
                    Files.writeString(tmp, cacheJson.encodeToString(update))
                    Files.move(tmp, file.path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } else {
                    Files.deleteIfExists(file.path)
                }
                true
            }
        }

        // Startup purge reads both files once.
        runSweep(null)
        check(readPaths.size == 2)

        // Library sync updates origin for both tracks (initially inLibrary=false), reading only to rewrite origin.
        readPaths.clear()
        val members = mapOf(trackA.key to trackA, trackB.key to trackB)
        runSweep(members)
        check(readPaths.size == 2)

        // Subsequent library sync (or startup purge -> sync when origins already match) reads zero files.
        readPaths.clear()
        runSweep(members)
        check(readPaths.isEmpty())

        // Modifying a file externally invalidates its stamp so only that file is re-read and purged.
        Files.writeString(pathA, "{corrupted")
        runSweep(members)
        check(readPaths == listOf(pathA))
        check(Files.notExists(pathA) && Files.exists(pathB))
    }
}

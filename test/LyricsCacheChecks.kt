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
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.confirmedAbsent
import dev.gaboron.spwlyrics.integration.stableLibrary
import dev.gaboron.spwlyrics.storage.CachedLyrics
import dev.gaboron.spwlyrics.storage.FileLyricsCache
import dev.gaboron.spwlyrics.storage.ManualOverride
import dev.gaboron.spwlyrics.storage.ReadableCacheLayout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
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
            val track = TrackQuery("Song", listOf("Singer"), "Album",
                path = music.resolve("song.flac").toString(), trackId = "one")
            val layout = ReadableCacheLayout(root)
            layout.prepare()
            val file = layout.lyrics(track)
            val cache = FileLyricsCache(root)
            cache.putOverride(track, ManualOverride(local = true))
            cache.putLyrics(track, expired)
            val library = listOf(track)
            check(!stableLibrary(library, emptyList()))
            check(!stableLibrary(library, listOf(track.copy(path = ""))))
            check(stableLibrary(library, library))
            repeat(2) { cache.maintain(library, { error("library member") }, { emptySet() }) }
            check(Files.exists(file) && cache.getLyrics(track) == null)
            val reopened = FileLyricsCache(root)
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
            temporaryAndConcurrent(root, track, layout)
            val disk = root.resolve("cache")
            roundTrips(disk, track)
            upgradesAndCollisions(disk, track)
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
            val value = fresh.copy(document = doc, encoded = SpwLyricsEncoder.encode(doc),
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
            root.parent.resolve("amll/amll-index.jsonl"),
            file.resolveSibling("外部歌词 [123456789abc].json"),
            file.resolveSibling("old - uri [0123456789ab].json"),
        )
        val keep = listOf(root.resolve("AMLL 索引/raw-lyrics-index.jsonl"), root.resolve("index.jsonl"),
            root.parent.resolve("歌词延迟/song.json"), root.parent.resolve("song.ttml"), root.parent.resolve("amll/other.jsonl"))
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
        check(FileLyricsCache(root).getOverride(external)?.local == true)
        cache.putLyrics(external, fresh)
        check(FileLyricsCache(root).getLyrics(external.copy(title = "changed"))?.document == fresh.document)
    }

    private fun temporaryAndConcurrent(root: Path, track: TrackQuery, layout: ReadableCacheLayout) {
        val cache = FileLyricsCache(root)
        val external = track.copy(playbackUri = "service:1")
        val old = layout.lyrics(external)
        val corrupted = Files.writeString(layout.lyrics(track), "{")
        val recent = Files.createTempFile(old.parent, old.fileName.toString(), ".tmp")
        val stale = Files.createTempFile(old.parent, old.fileName.toString(), ".tmp")
        Files.setLastModifiedTime(stale, FileTime.from(Instant.now().minus(Duration.ofDays(2))))
        val unrelated = Files.writeString(old.parent.resolve("notes.json"), "keep")
        val link = layout.lyrics(track.copy(title = "link"))
        val linked = runCatching { Files.createSymbolicLink(link, unrelated) }.isSuccess
        val flat = Files.writeString(root.resolve("lyrics-" + track.key + ".json"), "{}")
        cache.putLyrics(external, expired)
        cache.maintain(emptyList(), { true }, { emptySet() })
        check(listOf(old, corrupted, stale, flat).all { Files.notExists(it) })
        check(Files.exists(recent) && Files.readString(unrelated) == "keep")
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
}

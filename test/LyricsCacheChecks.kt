package dev.gaboron.spwlyrics.regression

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

internal object LyricsCacheChecks {
    private val fresh = CachedLyrics(LyricsDocument(LyricsSource.QQ, LyricsFormat.LRC, emptyList()),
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
            Files.writeString(file, Json.encodeToString(expired))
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
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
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

package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.AutomaticReplacementPolicy
import dev.gaboron.spwlyrics.application.LyricsLoadCoordinator
import dev.gaboron.spwlyrics.application.LyricsLoadPhase
import dev.gaboron.spwlyrics.application.LyricsRefreshBridge
import dev.gaboron.spwlyrics.application.LyricsResolver
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.LocalTtmlLyricsLoader
import dev.gaboron.spwlyrics.storage.FileLyricsCache
import java.nio.file.Files

internal object GenerationPlaybackChecks {
    fun run() {
        val root = Files.createTempDirectory("spw-generated-playback")
        try {
            val audio = Files.createFile(root.resolve("song.flac"))
            Files.writeString(root.resolve("song.lrc"), "[00:03.00]original line\n")
            val ttml = root.resolve("song.ttml")
            Files.writeString(ttml, """
                <tt xmlns="http://www.w3.org/ns/ttml">
                  <body><div><p begin="1s" end="2s"><span begin="1s" end="2s">generated words</span></p></div></body>
                </tt>
            """.trimIndent())
            val q = TrackQuery("Song", listOf("Artist"), "Album", path = audio.toString())
            val cacheRoot = root.resolve("cache")
            val refresh = object : LyricsRefreshBridge { override fun reloadCurrentLyrics() = true }
            val loader = LocalTtmlLyricsLoader(readEmbedded = { null })
            val policy = AutomaticReplacementPolicy.MANUAL_ONLY
            LyricsLoadCoordinator(FileLyricsCache(cacheRoot), LyricsResolver(emptyList()), refresh).use { coordinator ->
                coordinator.savedLyrics(q, "ttml")
            }
            // The selection must survive reopening and not depend on an in-memory playback draft.
            val reopened = FileLyricsCache(cacheRoot)
            check(reopened.getSelection(q)?.sidecarExtension == "ttml")
            LyricsLoadCoordinator(reopened, LyricsResolver(emptyList()), refresh).use { coordinator ->
                fun load() = coordinator.onLoad(
                    q, LyricsLoadPhase.BEFORE_LOCAL, policy,
                    localEmbedded = { error("A generated sidecar must not trigger an embedded lookup") },
                    localSidecar = { loader.loadSavedSidecar(q.path, it) },
                )
                check(load() == Files.readString(ttml))
                coordinator.restoredLocalLyrics(q)
                check(load() == null)
                loader.observeOriginal(q.path)
                check(loader.original(q.path, false) == null)
                coordinator.savedLyrics(q, "ttml")
                Files.delete(ttml)
                check(load() == null) // Let the host handle its original LRC after deletion.
                coordinator.restoredLocalLyrics(q)
                check(reopened.getSelection(q)?.sidecarExtension == null)
                check(Files.readString(root.resolve("song.lrc")).contains("original line"))
            }
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }
}

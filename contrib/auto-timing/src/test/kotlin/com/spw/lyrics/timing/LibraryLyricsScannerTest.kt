package com.spw.lyrics.timing

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryLyricsScannerTest {
    @Test
    fun `respects SPW retrieval order and supports GBK and UTF16 BOM external files`() {
        val dir = testScratchDir("scanner-precedence")
        val audio = dir.resolve("song.mp3")
        Files.writeString(audio, "fake-mp3")

        val lrc = dir.resolve("song.lrc")
        val gbkBytes = "[00:01.00]中文逐行歌词\n[00:04.00]第二行".toByteArray(Charset.forName("GB18030"))
        Files.write(lrc, gbkBytes)

        val spl = dir.resolve("song.spl")
        val utf16 = "\uFEFF[00:01.000]中<00:01.500>文<00:02.000>\n".toByteArray(StandardCharsets.UTF_16LE)
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "[00:01.000]中<00:01.500>文<00:02.000>\n".toByteArray(StandardCharsets.UTF_16LE)
        Files.write(spl, bom)

        val scanner = LibraryLyricsScanner(
            embeddedReader = object : EmbeddedLyricsReader {
                override fun read(audioPath: Path): String = "纯音乐，请欣赏"
            },
            cacheStore = ScanCacheStore(dir.resolve("scan_cache.json"))
        )
        val exec = Executors.newFixedThreadPool(2)
        try {
            val tracks = listOf(
                LibraryTrackInfo("1", "Song", "Artist", "Album", audio.toString(), 180_000L),
                LibraryTrackInfo("2", "Remote", "Artist", "Album", "https://example.com/a.mp3", 180_000L),
                LibraryTrackInfo("3", "Cue", "Artist", "Album", "${audio}#1", 180_000L)
            )
            val splFirst = scanner.scan(tracks, listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED), exec)
            assertEquals(3, splFirst.results.size)
            assertEquals(LyricsOrigin.SPL, splFirst.results[0].effectiveOrigin)
            assertEquals(LyricsCategory.WORD_SYNCED, splFirst.results[0].effectiveCategory)
            assertFalse(splFirst.results[1].isLocalWritable)
            assertFalse(splFirst.results[2].isLocalWritable)

            // 二次扫描命中缓存，并能按新检索顺序切换生效源
            val lrcFirst = scanner.scan(tracks, listOf(LyricsOrigin.LRC, LyricsOrigin.SPL, LyricsOrigin.EMBEDDED), exec)
            assertTrue(lrcFirst.cacheHits >= 1)
            assertEquals(LyricsOrigin.LRC, lrcFirst.results[0].effectiveOrigin)
            assertEquals(LyricsCategory.LINE_SYNCED, lrcFirst.results[0].effectiveCategory)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun `scans 1000 synthetic tracks under 5 seconds`() {
        val dir = testScratchDir("scanner-bench-1000")
        val tracks = ArrayList<LibraryTrackInfo>(1000)
        for (i in 0 until 1000) {
            val audio = dir.resolve("track_$i.mp3")
            if (!Files.exists(audio)) Files.writeString(audio, "a")
            if (i % 2 == 0) {
                val lrc = dir.resolve("track_$i.lrc")
                if (!Files.exists(lrc)) {
                    Files.writeString(lrc, "[00:01.00]Line 1 of $i\n[00:03.00]Line 2 of $i\n", StandardCharsets.UTF_8)
                }
            }
            tracks += LibraryTrackInfo("$i", "Track $i", "Artist", "Album", audio.toString(), 120_000L)
        }

        val scanner = LibraryLyricsScanner(
            embeddedReader = object : EmbeddedLyricsReader {
                override fun read(audioPath: Path): String? = null
            },
            cacheStore = ScanCacheStore(dir.resolve("bench_cache.json"))
        )
        val exec = Executors.newFixedThreadPool(4)
        try {
            val summary = scanner.scan(
                tracks = tracks,
                retrievalOrder = listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED),
                executor = exec,
                forceRefresh = true
            )
            assertEquals(1000, summary.results.size)
            assertEquals(500, summary.results.count { it.effectiveCategory == LyricsCategory.LINE_SYNCED })
            assertEquals(500, summary.results.count { it.effectiveCategory == LyricsCategory.NO_LYRICS })
            assertTrue(summary.durationMs < 5_000L, "Expected < 5000ms for 1000 tracks, got ${summary.durationMs}ms")
        } finally {
            exec.shutdownNow()
        }
    }
}

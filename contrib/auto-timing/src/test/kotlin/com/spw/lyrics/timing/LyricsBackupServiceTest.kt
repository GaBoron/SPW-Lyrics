package com.spw.lyrics.timing

import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LyricsBackupServiceTest {
    private val aligned = AlignedLyricsDocument(
        lines = listOf(AlignedLyricsLine(1000, 1800, listOf(WordCell(1000, 1800, "词"))))
    )

    @Test
    fun `batch and track rollback preserve original sidecar bytes`() {
        val text = "[00:01.00]你好\r\n[00:02.00]世界\r\n"
        for (encoding in listOf(Charset.forName("GB18030"), Charsets.UTF_16)) {
            val dir = testScratchDir("rollback-charset")
            val audio = Files.createFile(dir.resolve("song.flac"))
            val bytes = text.toByteArray(encoding)
            val lrc = Files.write(dir.resolve("song.lrc"), bytes)
            val backups = LyricsBackupService(dir.resolve("backups"), reloader = {})
            val saver = LyricsSaveService(backups, reloader = { ReloadOutcome(false, "") })
            saver.saveAlignedTrack(audio, aligned, LyricsExportFormat.ENHANCED_LRC_ANGLE, emptyList(), "first").getOrThrow()
            assertFalse(Files.readAllBytes(lrc).contentEquals(bytes))
            backups.restoreBatch("first").getOrThrow()
            assertContentEquals(bytes, Files.readAllBytes(lrc))
            Files.writeString(lrc, "replacement")
            backups.restoreTrackToOriginal(audio).getOrThrow()
            assertContentEquals(bytes, Files.readAllBytes(lrc))
            assertEquals(text, backups.findOriginalCleanLyricsForTrack(audio)?.second)
        }
    }

    @Test
    fun `track rollback restores each target once and recycles only new sidecars of this track`() {
        val dir = testScratchDir("rollback-targets")
        val audio = Files.createFile(dir.resolve("song.flac"))
        val other = Files.createFile(dir.resolve("other.flac"))
        val original = "[00:01.00]你好\n[00:02.00]世界\n"
        val lrc = Files.writeString(dir.resolve("song.lrc"), original)
        val spl = dir.resolve("song.spl")
        var embedded = "旧标签"
        val reloads = mutableListOf<Path>()
        val backups = LyricsBackupService(
            baseDir = dir.resolve("backups"),
            embeddedReader = { embedded },
            embeddedWriter = { _, text -> embedded = text; Result.success("ok") },
            reloader = { reloads.add(it) }
        )
        val saver = LyricsSaveService(
            backupService = backups,
            writeAccessChecker = { true },
            embeddedWriter = { _, text -> embedded = text; Result.success("ok") },
            reloader = { ReloadOutcome(false, "") }
        )
        saver.saveAlignedTrack(audio, aligned, LyricsExportFormat.SPL, emptyList(), "first").getOrThrow()
        saver.saveAlignedTrack(other, aligned, LyricsExportFormat.SPL, emptyList(), "first").getOrThrow()
        saver.saveAlignedTrack(audio, aligned, LyricsExportFormat.ENHANCED_LRC_ANGLE, emptyList(), "second").getOrThrow()
        saver.saveAlignedTrack(audio, aligned, LyricsExportFormat.EMBEDDED_SPL, emptyList(), "second").getOrThrow()
        saver.saveAlignedTrack(audio, aligned, LyricsExportFormat.SPL, emptyList(), "third").getOrThrow()
        // An older, still-open batch can contain the newest snapshot for this target.
        saver.saveAlignedTrack(audio, aligned, LyricsExportFormat.ENHANCED_LRC_BRACKET, emptyList(), "first").getOrThrow()

        val recycled = mutableListOf<Path>()
        backups.restoreTrackToOriginal(audio) {
            recycled.add(it)
            Files.move(it, dir.resolve("trash-${it.fileName}"))
        }.getOrThrow()
        assertEquals(original, Files.readString(lrc))
        assertEquals("旧标签", embedded)
        assertEquals(listOf(spl), recycled)
        assertFalse(Files.exists(spl))
        assertTrue(Files.isRegularFile(dir.resolve("other.spl")))
        assertEquals(listOf(audio), reloads)
    }

    @Test
    fun `a missing original is not treated as an instruction to recycle generated lyrics`() {
        val dir = testScratchDir("rollback-missing")
        val audio = Files.createFile(dir.resolve("song.flac"))
        val lrc = Files.writeString(dir.resolve("song.lrc"), "original")
        val root = dir.resolve("backups")
        val backups = LyricsBackupService(root, reloader = {})
        val spl = dir.resolve("song.spl")
        backups.backupBeforeWrite(audio, LyricsExportFormat.SPL, spl, "one").getOrThrow()
        Files.writeString(spl, "generated")
        val record = backups.backupBeforeWrite(audio, LyricsExportFormat.ENHANCED_LRC_ANGLE, lrc, "one").getOrThrow()
        Files.writeString(lrc, "updated")
        Files.delete(root.resolve("one").resolve(requireNotNull(record.backupFile)))

        val recycled = mutableListOf<Path>()
        assertTrue(backups.restoreTrackToOriginal(audio) { recycled.add(it) }.isFailure)
        assertTrue(recycled.isEmpty())
        assertEquals("updated", Files.readString(lrc))
    }
}

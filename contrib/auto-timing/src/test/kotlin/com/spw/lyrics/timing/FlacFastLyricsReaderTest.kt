package com.spw.lyrics.timing

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FlacFastLyricsReaderTest {
    @Test
    fun `extracts LYRICS while skipping large PICTURE block`() {
        val tmpDir = testScratchDir("flac-reader")
        val flacFile = tmpDir.resolve("sample.flac")

        val fakePicture = ByteArray(256 * 1024) { 0x5A }
        val vorbisPayload = buildVorbisComment(
            "reference libFLAC",
            listOf("TITLE=Demo", "lyrics=[00:01.00]Line One\n[00:02.00]Line Two")
        )

        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
        // Block 1: PICTURE (type 6), not last
        writeFlacBlockHeader(out, isLast = false, blockType = 6, length = fakePicture.size)
        out.write(fakePicture)
        // Block 2: VORBIS_COMMENT (type 4), last
        writeFlacBlockHeader(out, isLast = true, blockType = 4, length = vorbisPayload.size)
        out.write(vorbisPayload)
        Files.write(flacFile, out.toByteArray())

        val extracted = FlacFastLyricsReader.readLyrics(flacFile)
        assertEquals("[00:01.00]Line One\n[00:02.00]Line Two", extracted)
    }

    @Test
    fun `falls back to UNSYNCEDLYRICS and returns null on invalid files`() {
        val tmpDir = testScratchDir("flac-reader-fallback")
        val flacFile = tmpDir.resolve("unsynced.flac")
        val vorbisPayload = buildVorbisComment(
            "vendor",
            listOf("UNSYNCEDLYRICS=Line A\nLine B")
        )
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(StandardCharsets.US_ASCII))
        writeFlacBlockHeader(out, isLast = true, blockType = 4, length = vorbisPayload.size)
        out.write(vorbisPayload)
        Files.write(flacFile, out.toByteArray())

        assertEquals("Line A\nLine B", FlacFastLyricsReader.readLyrics(flacFile))

        val badFile = tmpDir.resolve("not_flac.flac")
        Files.writeString(badFile, "ID3broken")
        assertNull(FlacFastLyricsReader.readLyrics(badFile))
    }

    private fun writeFlacBlockHeader(out: ByteArrayOutputStream, isLast: Boolean, blockType: Int, length: Int) {
        val first = (if (isLast) 0x80 else 0) or (blockType and 0x7F)
        out.write(first)
        out.write((length ushr 16) and 0xFF)
        out.write((length ushr 8) and 0xFF)
        out.write(length and 0xFF)
    }

    private fun buildVorbisComment(vendor: String, comments: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendorBytes = vendor.toByteArray(StandardCharsets.UTF_8)
        writeIntLE(out, vendorBytes.size)
        out.write(vendorBytes)
        writeIntLE(out, comments.size)
        for (c in comments) {
            val bytes = c.toByteArray(StandardCharsets.UTF_8)
            writeIntLE(out, bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun writeIntLE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }
}

internal fun testScratchDir(name: String): Path {
    val base = System.getProperty("spw.lt.test.workspace")
        ?.takeIf { it.isNotBlank() }
        ?.let { Path.of(it) }
        ?: Path.of(".tmp", "test-data")
    Files.createDirectories(base)
    return Files.createTempDirectory(base, "$name-")
}

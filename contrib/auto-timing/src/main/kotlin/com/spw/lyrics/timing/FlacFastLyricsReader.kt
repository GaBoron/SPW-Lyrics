package com.spw.lyrics.timing

import java.io.EOFException
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/**
 * 极速 FLAC 内嵌歌词读取器：直接跳过 PICTURE / PADDING / SEEKTABLE 等大块，
 * 仅解析 VORBIS_COMMENT (block type = 4) 中的 LYRICS / UNSYNCEDLYRICS 字段。
 */
internal object FlacFastLyricsReader {
    private const val BLOCK_TYPE_VORBIS_COMMENT = 4
    private const val MAX_VORBIS_COMMENT_BYTES = 8 * 1024 * 1024

    fun readLyrics(path: Path): String? {
        return try {
            RandomAccessFile(path.toFile(), "r").use { raf ->
                val fileLength = raf.length()
                if (fileLength < 8L) return null
                val magic = ByteArray(4)
                raf.readFully(magic)
                if (magic[0] != 'f'.code.toByte() ||
                    magic[1] != 'L'.code.toByte() ||
                    magic[2] != 'a'.code.toByte() ||
                    magic[3] != 'C'.code.toByte()
                ) {
                    return null
                }

                var fallbackUnsynced: String? = null
                while (raf.filePointer + 4L <= fileLength) {
                    val header = ByteArray(4)
                    raf.readFully(header)
                    val firstByte = header[0].toInt() and 0xFF
                    val isLast = (firstByte and 0x80) != 0
                    val blockType = firstByte and 0x7F
                    val blockLength = ((header[1].toInt() and 0xFF) shl 16) or
                        ((header[2].toInt() and 0xFF) shl 8) or
                        (header[3].toInt() and 0xFF)

                    val nextPos = raf.filePointer + blockLength.toLong()
                    if (blockLength < 0 || nextPos > fileLength) {
                        break
                    }

                    if (blockType == BLOCK_TYPE_VORBIS_COMMENT && blockLength in 8..MAX_VORBIS_COMMENT_BYTES) {
                        val payload = ByteArray(blockLength)
                        raf.readFully(payload)
                        val parsed = parseVorbisCommentLyrics(payload)
                        if (parsed.lyrics != null) return parsed.lyrics
                        if (parsed.unsyncedLyrics != null && fallbackUnsynced == null) {
                            fallbackUnsynced = parsed.unsyncedLyrics
                        }
                        if (isLast) break
                    } else {
                        raf.seek(nextPos)
                    }

                    if (isLast) break
                }
                fallbackUnsynced
            }
        } catch (_: EOFException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    private data class VorbisLyricsPair(val lyrics: String?, val unsyncedLyrics: String?)

    private fun parseVorbisCommentLyrics(payload: ByteArray): VorbisLyricsPair {
        var offset = 0
        val vendorLen = readUInt32LE(payload, offset) ?: return VorbisLyricsPair(null, null)
        offset += 4
        if (vendorLen < 0 || vendorLen > payload.size - offset) return VorbisLyricsPair(null, null)
        offset += vendorLen

        val commentCount = readUInt32LE(payload, offset) ?: return VorbisLyricsPair(null, null)
        offset += 4
        if (commentCount < 0 || commentCount > 4096) return VorbisLyricsPair(null, null)

        var lyrics: String? = null
        var unsynced: String? = null
        for (i in 0 until commentCount) {
            val itemLen = readUInt32LE(payload, offset) ?: break
            offset += 4
            if (itemLen < 0 || itemLen > payload.size - offset) break
            val entry = String(payload, offset, itemLen, StandardCharsets.UTF_8)
            offset += itemLen

            val eq = entry.indexOf('=')
            if (eq <= 0) continue
            val key = entry.substring(0, eq).trim()
            val value = entry.substring(eq + 1)
            if (key.equals("LYRICS", ignoreCase = true) && value.isNotBlank() && lyrics == null) {
                lyrics = value
            } else if (key.equals("UNSYNCEDLYRICS", ignoreCase = true) && value.isNotBlank() && unsynced == null) {
                unsynced = value
            }
        }
        return VorbisLyricsPair(lyrics, unsynced)
    }

    private fun readUInt32LE(buf: ByteArray, offset: Int): Int? {
        if (offset < 0 || offset + 4 > buf.size) return null
        val b0 = buf[offset].toInt() and 0xFF
        val b1 = buf[offset + 1].toInt() and 0xFF
        val b2 = buf[offset + 2].toInt() and 0xFF
        val b3 = buf[offset + 3].toInt() and 0xFF
        val value = b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        return if (value < 0) null else value
    }
}

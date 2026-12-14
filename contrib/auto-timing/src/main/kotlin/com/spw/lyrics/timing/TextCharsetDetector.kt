package com.spw.lyrics.timing

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

internal data class DecodedText(val text: String, val charsetName: String)

/** BOM 感知与多编码自动探测（UTF-8 / UTF-16LE / UTF-16BE / GB18030 / Shift_JIS / ISO-8859-1）。 */
internal object TextCharsetDetector {
    private val GB18030: Charset = runCatching { Charset.forName("GB18030") }.getOrElse { StandardCharsets.UTF_8 }
    private val SHIFT_JIS: Charset = runCatching { Charset.forName("Shift_JIS") }.getOrElse { StandardCharsets.UTF_8 }

    fun readFile(path: Path): DecodedText = decodeBytes(Files.readAllBytes(path))

    fun decodeBytes(bytes: ByteArray): DecodedText {
        if (bytes.isEmpty()) return DecodedText("", "UTF-8")

        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return DecodedText(String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8), "UTF-8-BOM")
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return DecodedText(String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE), "UTF-16LE")
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return DecodedText(String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE), "UTF-16BE")
        }

        tryDecodeStrict(bytes, StandardCharsets.UTF_8)?.let {
            return DecodedText(it, "UTF-8")
        }
        tryDecodeStrict(bytes, GB18030)?.let {
            return DecodedText(it, GB18030.name())
        }
        tryDecodeStrict(bytes, SHIFT_JIS)?.let {
            return DecodedText(it, SHIFT_JIS.name())
        }
        return DecodedText(String(bytes, StandardCharsets.ISO_8859_1), "ISO-8859-1")
    }

    private fun tryDecodeStrict(bytes: ByteArray, charset: Charset): String? = try {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        null
    }
}

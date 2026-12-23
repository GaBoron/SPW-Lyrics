package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.InflaterInputStream

/**
 * Decodes and parses Kuwo `newlyric.kuwo.cn` payloads (`LRCX` word-synced or `LRC` line-synced).
 */
internal object KuwoLrcxCodec {
    private val XOR_KEY = "yeelion".toByteArray(StandardCharsets.US_ASCII)
    private val GB18030: Charset = runCatching { Charset.forName("GB18030") }.getOrDefault(StandardCharsets.UTF_8)
    private val KUWO_KEY_REGEX = Regex("""^\[kuwo:(\d+)]""", RegexOption.IGNORE_CASE)
    private val OFFSET_REGEX = Regex("""^\[offset:(-?\d+)]""", RegexOption.IGNORE_CASE)
    private val LINE_REGEX = Regex("""^\[(\d+):(\d{2})(?:\.(\d{1,3}))?](.*)$""")
    private val WORD_REGEX = Regex("""<(-?\d+),(-?\d+)>([^<]*)""")

    fun encryptRequestParams(params: String): String {
        val raw = params.toByteArray(StandardCharsets.UTF_8)
        val xored = ByteArray(raw.size) { i -> (raw[i].toInt() xor XOR_KEY[i % XOR_KEY.size].toInt()).toByte() }
        return Base64.getEncoder().encodeToString(xored)
    }

    /** Decrypts the raw binary body returned by `newlyric.kuwo.cn/newlyric.lrc`. */
    fun decryptPayload(responseBytes: ByteArray): String? {
        if (responseBytes.isEmpty()) return null
        val headerText = String(responseBytes, 0, minOf(responseBytes.size, 256), StandardCharsets.ISO_8859_1)
        if (!headerText.startsWith("tp=content", ignoreCase = true)) return null
        val separatorIndex = findHeaderSeparator(responseBytes)
        if (separatorIndex < 0) return null
        val compressed = responseBytes.copyOfRange(separatorIndex, responseBytes.size)
        val inflated = runCatching {
            InflaterInputStream(compressed.inputStream()).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            }
        }.getOrNull() ?: return null

        val text = String(inflated, GB18030)
        // LRCX payloads wrap an XOR-obfuscated Base64 string after zlib decompression.
        if (text.contains("[kuwo:", ignoreCase = true) || LINE_REGEX.containsMatchIn(text.lineSequence().firstOrNull().orEmpty())) {
            return text
        }
        val compact = text.trim().replace("\r", "").replace("\n", "")
        val decoded = runCatching { Base64.getMimeDecoder().decode(compact) }.getOrNull() ?: return text
        val plain = ByteArray(decoded.size) { i -> (decoded[i].toInt() xor XOR_KEY[i % XOR_KEY.size].toInt()).toByte() }
        return String(plain, GB18030)
    }

    /** Parses decrypted Kuwo LRCX/LRC text into a [LyricsDocument]. */
    fun parse(text: String, source: LyricsSource = LyricsSource.KUWO): LyricsDocument? {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        var k1 = 0
        var k2 = 0
        var offsetMs = 0L
        val lines = mutableListOf<LyricLine>()

        for (rawLine in normalized.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            KUWO_KEY_REGEX.find(trimmed)?.let { match ->
                val keyValue = match.groupValues[1].toIntOrNull(8) ?: return@let
                k1 = keyValue / 10
                k2 = keyValue % 10
                return@let
            }
            OFFSET_REGEX.find(trimmed)?.let { match ->
                offsetMs = match.groupValues[1].toLongOrNull() ?: 0L
                return@let
            }
            val match = LINE_REGEX.matchEntire(trimmed) ?: continue
            val minutes = match.groupValues[1].toLongOrNull() ?: continue
            val seconds = match.groupValues[2].toLongOrNull() ?: continue
            val fraction = match.groupValues[3]
            val millis = when (fraction.length) {
                0 -> 0L
                1 -> fraction.toLong() * 100L
                2 -> fraction.toLong() * 10L
                else -> fraction.take(3).toLong()
            }
            val startMs = (minutes * 60_000L + seconds * 1_000L + millis + offsetMs).coerceAtLeast(0L)
            val body = match.groupValues[4]

            val wordMatches = WORD_REGEX.findAll(body).toList()
            if (wordMatches.isNotEmpty()) {
                val fullText = wordMatches.joinToString("") { it.groupValues[3] }
                if (fullText.isBlank()) continue
                val words = if (k1 > 0 && k2 > 0) {
                    val rawWords = wordMatches.mapNotNull { wordMatch ->
                        val p1 = wordMatch.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                        val p2 = wordMatch.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                        val token = wordMatch.groupValues[3]
                        if (token.isEmpty()) return@mapNotNull null
                        val wordOffset = (p1 + p2) / (2L * k1)
                        val wordDuration = (p1 - p2) / (2L * k2)
                        val wordStart = (startMs + wordOffset).coerceAtLeast(0L)
                        val wordEnd = (wordStart + wordDuration.coerceAtLeast(0L)).coerceAtLeast(wordStart)
                        LyricWord(wordStart, wordEnd, token)
                    }
                    rawWords.takeIf { it.isNotEmpty() && isMonotonic(it) }.orEmpty()
                } else {
                    emptyList()
                }
                val endMs = words.lastOrNull()?.endMs
                lines += LyricLine(startMs = startMs, endMs = endMs, text = fullText, words = words)
            } else if (body.isNotBlank()) {
                lines += LyricLine(startMs = startMs, endMs = null, text = body.trim())
            }
        }

        if (lines.isEmpty()) return null
        return LyricsDocument(source, LyricsFormat.LRC, lines)
    }

    private fun isMonotonic(words: List<LyricWord>): Boolean =
        words.zipWithNext().all { (left, right) -> left.startMs <= right.startMs }

    private fun findHeaderSeparator(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i + 4
            }
        }
        return -1
    }
}

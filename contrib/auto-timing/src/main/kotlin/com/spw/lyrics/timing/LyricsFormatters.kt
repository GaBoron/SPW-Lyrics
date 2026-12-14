package com.spw.lyrics.timing

import java.util.Locale

/** 统一歌词 IR 到多格式序列化器：SPL / 增强 LRC / 音频内嵌 / AMLL TTML。 */
internal object LyricsFormatters {
    private val HEADER_ORDER = listOf("ti", "ar", "al", "by", "offset")

    /** 钳位所有行与词单元时间戳，保证单调递增且满足 startMs <= endMs <= next.startMs。 */
    fun sanitizeMonotonic(doc: AlignedLyricsDocument): AlignedLyricsDocument {
        var prevLineEnd = 0L
        val sanitized = doc.lines.map { line ->
            val rawStart = line.startMs.coerceAtLeast(0L)
            if (line.isMetadataLine || line.cells.isEmpty()) {
                val end = line.endMs.coerceAtLeast(rawStart)
                prevLineEnd = maxOf(prevLineEnd, rawStart)
                line.copy(startMs = rawStart, endMs = end)
            } else {
                val lineStart = rawStart
                var cellCursor = lineStart
                val fixedCells = line.cells.mapIndexed { idx, cell ->
                    val s = cell.startMs.coerceAtLeast(cellCursor)
                    val e = cell.endMs.coerceAtLeast(s)
                    cellCursor = e
                    WordCell(s, e, cell.text)
                }
                val lineEnd = maxOf(line.endMs, fixedCells.last().endMs).coerceAtLeast(lineStart)
                prevLineEnd = maxOf(prevLineEnd, lineEnd)
                line.copy(startMs = lineStart, endMs = lineEnd, cells = fixedCells)
            }
        }
        return doc.copy(lines = sanitized)
    }

    fun formatTimestamp(ms: Long, precision: TimestampPrecision): String {
        val safeMs = ms.coerceAtLeast(0L)
        val totalSeconds = safeMs / 1_000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        val millis = safeMs % 1_000L
        return when (precision) {
            TimestampPrecision.CENTIS -> {
                val centis = (millis / 10L).coerceIn(0L, 99L)
                String.format(Locale.ROOT, "%02d:%02d.%02d", minutes, seconds, centis)
            }
            TimestampPrecision.MILLIS -> {
                String.format(Locale.ROOT, "%02d:%02d.%03d", minutes, seconds, millis)
            }
        }
    }

    fun emit(doc: AlignedLyricsDocument, format: LyricsExportFormat): String = when (format) {
        LyricsExportFormat.SPL -> toSpl(doc, TimestampPrecision.MILLIS)
        LyricsExportFormat.ENHANCED_LRC_ANGLE -> toEnhancedLrc(doc, useAngleBrackets = true, precision = TimestampPrecision.CENTIS)
        LyricsExportFormat.ENHANCED_LRC_BRACKET -> toEnhancedLrc(doc, useAngleBrackets = false, precision = TimestampPrecision.CENTIS)
        LyricsExportFormat.EMBEDDED_SPL -> toEmbeddedLyrics(doc, useSplSyntax = true)
        LyricsExportFormat.EMBEDDED_LRC -> toEmbeddedLyrics(doc, useSplSyntax = false)
        LyricsExportFormat.EMBEDDED_TTML -> toTtml(doc)
        LyricsExportFormat.TTML -> toTtml(doc)
    }

    /** 输出 Salt Player 原生 .spl 逐字歌词。 */
    fun toSpl(
        doc: AlignedLyricsDocument,
        precision: TimestampPrecision = TimestampPrecision.MILLIS
    ): String = buildLineBasedLyrics(
        doc = doc,
        useAngleBrackets = true,
        precision = precision
    )

    /** 输出增强 .lrc（支持尖括号 <mm:ss.xx> 或方括号 [mm:ss.xx]）。 */
    fun toEnhancedLrc(
        doc: AlignedLyricsDocument,
        useAngleBrackets: Boolean = true,
        precision: TimestampPrecision = TimestampPrecision.CENTIS
    ): String = buildLineBasedLyrics(
        doc = doc,
        useAngleBrackets = useAngleBrackets,
        precision = precision
    )

    fun toEmbeddedLyrics(doc: AlignedLyricsDocument, useSplSyntax: Boolean = true): String =
        if (useSplSyntax) toSpl(doc, TimestampPrecision.MILLIS)
        else toEnhancedLrc(doc, useAngleBrackets = true, precision = TimestampPrecision.CENTIS)

    /** 输出 AMLL 兼容逐字 .ttml XML。 */
    fun toTtml(doc: AlignedLyricsDocument): String {
        val clean = sanitizeMonotonic(doc)
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        sb.append(
            """<tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:amll="http://www.example.com/ns/amll" xmlns:itunes="http://music.apple.com/lyric-ttml-internal" xml:space="preserve">"""
        ).append('\n')
        sb.append("  <head>\n    <metadata>\n")
        val title = clean.headers["ti"]
        val artist = clean.headers["ar"]
        val album = clean.headers["al"]
        if (!title.isNullOrBlank()) {
            sb.append("      <ttm:title>").append(escapeXml(title)).append("</ttm:title>\n")
        }
        if (!artist.isNullOrBlank()) {
            sb.append("""      <ttm:agent type="person" xml:id="v1"><ttm:name type="full">""")
                .append(escapeXml(artist))
                .append("</ttm:name></ttm:agent>\n")
        }
        if (!album.isNullOrBlank()) {
            sb.append("""      <amll:meta key="album" value="""").append(escapeXmlAttr(album)).append("\" />\n")
        }
        sb.append("    </metadata>\n  </head>\n")

        val bodyBegin = clean.lines.firstOrNull()?.startMs ?: 0L
        val bodyEnd = clean.lines.maxOfOrNull { it.endMs } ?: bodyBegin
        sb.append("  <body dur=\"").append(formatTtmlTime(bodyEnd)).append("\">\n")
        sb.append("    <div begin=\"").append(formatTtmlTime(bodyBegin))
            .append("\" end=\"").append(formatTtmlTime(bodyEnd)).append("\">\n")

        var keyIndex = 1
        for (line in clean.lines) {
            if (line.isMetadataLine) continue
            val beginStr = formatTtmlTime(line.startMs)
            val endStr = formatTtmlTime(line.endMs)
            sb.append("      <p begin=\"").append(beginStr)
                .append("\" end=\"").append(endStr)
                .append("\" itunes:key=\"L").append(keyIndex++).append("\">")

            if (line.cells.isEmpty()) {
                sb.append(escapeXml(line.plainText))
            } else {
                line.cells.forEachIndexed { idx, cell ->
                    val next = line.cells.getOrNull(idx + 1)
                    val hasPauseGap = next != null && next.startMs > cell.endMs
                    val (core, trailingWs) = if (hasPauseGap) {
                        splitTrailingWhitespace(cell.text)
                    } else {
                        cell.text to ""
                    }
                    if (hasPauseGap && core.isNotEmpty() && trailingWs.isNotEmpty()) {
                        sb.append("<span begin=\"").append(formatTtmlTime(cell.startMs))
                            .append("\" end=\"").append(formatTtmlTime(cell.endMs))
                            .append("\">").append(escapeXml(core)).append("</span>")
                            .append(escapeXml(trailingWs))
                    } else {
                        sb.append("<span begin=\"").append(formatTtmlTime(cell.startMs))
                            .append("\" end=\"").append(formatTtmlTime(cell.endMs))
                            .append("\">").append(escapeXml(cell.text)).append("</span>")
                    }
                }
            }
            for (tr in line.translations) {
                if (tr.isNotBlank()) {
                    sb.append("<span ttm:role=\"x-translation\">").append(escapeXml(tr)).append("</span>")
                }
            }
            for (ro in line.romanizations) {
                if (ro.isNotBlank()) {
                    sb.append("<span ttm:role=\"x-roman\">").append(escapeXml(ro)).append("</span>")
                }
            }
            sb.append("</p>\n")
        }

        sb.append("    </div>\n  </body>\n</tt>\n")
        return sb.toString()
    }

    private fun buildLineBasedLyrics(
        doc: AlignedLyricsDocument,
        useAngleBrackets: Boolean,
        precision: TimestampPrecision
    ): String {
        val clean = sanitizeMonotonic(doc)
        val open = if (useAngleBrackets) '<' else '['
        val close = if (useAngleBrackets) '>' else ']'
        val sb = StringBuilder()

        val emittedKeys = mutableSetOf<String>()
        for (key in HEADER_ORDER) {
            val value = clean.headers[key]
            if (!value.isNullOrBlank()) {
                sb.append('[').append(key).append(':').append(value).append("]\n")
                emittedKeys += key
            }
        }
        clean.headers.forEach { (key, value) ->
            if (key !in emittedKeys && value.isNotBlank()) {
                sb.append('[').append(key).append(':').append(value).append("]\n")
            }
        }

        for (line in clean.lines) {
            val linePrefix = "[${formatTimestamp(line.startMs, precision)}]"
            if (line.isMetadataLine || line.cells.isEmpty()) {
                val text = line.plainText.trim()
                if (text.isNotEmpty()) {
                    sb.append(linePrefix).append(text).append('\n')
                }
            } else {
                sb.append(linePrefix)
                var closedPrevGap = false
                line.cells.forEachIndexed { idx, cell ->
                    if (idx == 0) {
                        if (cell.startMs > line.startMs) {
                            sb.append(open).append(formatTimestamp(cell.startMs, precision)).append(close)
                        }
                    } else {
                        val prev = line.cells[idx - 1]
                        if (!closedPrevGap && cell.startMs > prev.endMs) {
                            sb.append(open).append(formatTimestamp(prev.endMs, precision)).append(close)
                        }
                        sb.append(open).append(formatTimestamp(cell.startMs, precision)).append(close)
                    }

                    val next = line.cells.getOrNull(idx + 1)
                    if (next != null && next.startMs > cell.endMs) {
                        val (core, trailingWs) = splitTrailingWhitespace(cell.text)
                        if (core.isNotEmpty() && trailingWs.isNotEmpty()) {
                            sb.append(core)
                                .append(open).append(formatTimestamp(cell.endMs, precision)).append(close)
                                .append(trailingWs)
                            closedPrevGap = true
                        } else {
                            sb.append(cell.text)
                            closedPrevGap = false
                        }
                    } else {
                        sb.append(cell.text)
                        closedPrevGap = false
                    }
                }
                val lastEnd = line.cells.last().endMs
                sb.append(open).append(formatTimestamp(lastEnd, precision)).append(close).append('\n')
            }

            for (tr in line.translations) {
                if (tr.isNotBlank()) sb.append(linePrefix).append(tr.trim()).append('\n')
            }
            for (ro in line.romanizations) {
                if (ro.isNotBlank()) sb.append(linePrefix).append(ro.trim()).append('\n')
            }
        }
        return sb.toString()
    }

    private fun splitTrailingWhitespace(text: String): Pair<String, String> {
        var cut = text.length
        while (cut > 0 && text[cut - 1].isWhitespace()) {
            cut--
        }
        return text.substring(0, cut) to text.substring(cut)
    }

    private fun formatTtmlTime(ms: Long): String {
        val safeMs = ms.coerceAtLeast(0L)
        val totalSeconds = safeMs / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        val millis = safeMs % 1_000L
        return if (hours > 0L) {
            String.format(Locale.ROOT, "%d:%02d:%02d.%03d", hours, minutes, seconds, millis)
        } else {
            String.format(Locale.ROOT, "%02d:%02d.%03d", minutes, seconds, millis)
        }
    }

    private fun escapeXml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                else -> append(ch)
            }
        }
    }

    private fun escapeXmlAttr(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }
}

package dev.gaboron.spwlyrics.domain

import dev.gaboron.spwlyrics.codec.LyricEditTime
import kotlinx.serialization.Serializable

/** Optional song chorus (highlight) time range in milliseconds. */
@Serializable
data class TrackChorus(
    val startMs: Long,
    val endMs: Long,
    val source: LyricsSource = LyricsSource.NETEASE,
    val remoteId: String = "",
) {
    init {
        require(startMs >= 0L && endMs > startMs) { "Invalid chorus time range: [$startMs, $endMs]" }
    }

    fun formatRange(): String = "${LyricEditTime.format(startMs)} - ${LyricEditTime.format(endMs)}"

    companion object {
        private val RANGE_SEPARATOR = Regex("""\s*(?:-|~|–|—|,)\s*""")

        fun parseRange(
            text: String,
            source: LyricsSource = LyricsSource.LOCAL,
            remoteId: String = "",
        ): TrackChorus? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split(RANGE_SEPARATOR)
            if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
            val start = runCatching { LyricEditTime.parse(parts[0]) }.getOrNull() ?: return null
            val end = runCatching { LyricEditTime.parse(parts[1]) }.getOrNull() ?: return null
            if (start < 0L || end <= start) return null
            return TrackChorus(start, end, source, remoteId)
        }

        fun normalizeRange(text: String): String {
            if (text.isBlank()) return ""
            return parseRange(text)?.formatRange()
                ?: throw IllegalArgumentException("副歌点格式无效，请填写开始和结束时间（例如 01:20.615 - 01:55.684），且结束时间须晚于开始时间。")
        }

        fun splitRaw(text: String): Pair<String, String> {
            if (text.isBlank()) return "" to ""
            val parts = text.split(RANGE_SEPARATOR, limit = 2)
            return if (parts.size == 2) parts[0].trim() to parts[1].trim() else text.trim() to ""
        }

        fun joinRaw(start: String, end: String): String {
            val s = start.trim()
            val e = end.trim()
            return if (s.isEmpty() && e.isEmpty()) "" else "$s - $e"
        }
    }
}

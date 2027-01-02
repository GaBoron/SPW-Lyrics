package dev.gaboron.spwlyrics.domain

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
}

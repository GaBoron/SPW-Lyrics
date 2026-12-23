package dev.gaboron.spwlyrics.domain

import kotlinx.serialization.Serializable

/**
 * Supported lyric and metadata sources.
 * Declaration order controls the UI list order; [priority] is the final tie-breaker
 * when parsed lyric quality and recording match confidence are equal (lower wins).
 */
@Serializable
enum class LyricsSource(val displayName: String, val priority: Int, val hasLyrics: Boolean = true) {
    AMLL("AMLL TTML DB", 0),
    QQ("QQ音乐", 4),
    LRCLIB("LRCLIB", 10),
    LUNABEAT("LunaBeat", 1),
    KUGOU("酷狗音乐", 6),
    UNISON("Unison", 2),
    NETEASE("网易云音乐", 7),
    SODA("汽水音乐", 5),
    KUWO("酷我音乐", 8),
    APPLE("Apple Music / lrc.red", 3),
    PETITLYRICS("PetitLyrics", 9),
    LRCSHARE("LrcShare", 11),
    MUSICBRAINZ("MusicBrainz（元数据）", 12, false),
    LOCAL("本地歌词", 13),
}

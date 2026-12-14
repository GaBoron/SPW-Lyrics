package com.spw.lyrics.timing

import dev.gaboron.spw.api.CurrentLyrics

internal data class CompanionStatus(
    val detected: Boolean = false,
    val trackTitle: String = "",
    val trackArtist: String = "",
    val trackPath: String = "",
    val format: String = "",
    val sourceName: String = "",
    val hasRelayableLineLyrics: Boolean = false,
    val relaySplText: String = ""
)

/**
 * 通过官方 MIT 客户端 CurrentLyrics (JMX dev.gaboron.spw:type=Lyrics,version=1) 与 SPW-Lyrics 联动，
 * 绝不反射 SPW-Lyrics 内部类。
 */
internal object SpwLyricsCompanionBridge {
    fun probeStatus(): CompanionStatus {
        val snap = CurrentLyrics.read() ?: return CompanionStatus(detected = false)
        val rawSpl = snap.lyrics.spl
        val relayable = if (rawSpl.isNotBlank() && snap.track.path.isNotBlank()) {
            val classified = LyricsClassifier.classify(rawSpl)
            classified.category == LyricsCategory.LINE_SYNCED
        } else {
            false
        }
        return CompanionStatus(
            detected = true,
            trackTitle = snap.track.title,
            trackArtist = snap.track.artist,
            trackPath = snap.track.path,
            format = snap.lyrics.format,
            sourceName = snap.lyrics.sourceName,
            hasRelayableLineLyrics = relayable,
            relaySplText = if (relayable) rawSpl else ""
        )
    }

    fun openSearchForCurrentTrack(): Result<String> = runCatching {
        val snap = CurrentLyrics.read() ?: error("未检测到运行中的 SPW-Lyrics 或当前无播放曲目")
        val ok = CurrentLyrics.openSearch(snap)
        if (!ok) error("SPW-Lyrics 未接受搜词请求（曲目可能已切换）")
        "已通知 SPW-Lyrics 打开当前曲目的联网搜词窗口"
    }
}

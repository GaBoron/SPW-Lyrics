@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.lyrics.timing

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import org.pf4j.Extension
import java.nio.file.Path

/**
 * 进程内播放扩展状态注册表：
 * 1) 实时试听草稿（updateLyrics / onBeforeLoadLyrics）：仅针对当前开启试听的曲目返回内存逐字 SPL，不改动磁盘；
 * 2) 实时播放进度与状态转发：驱动工作台内嵌逐字试听预览面板与原生播放页同步高亮；
 * 3) 切歌/停播触发 Deferred Commit 补写内嵌标签（防止正在播放被 BASS 锁占用的音轨丢失写入）。
 */
internal object PlaybackBridgeRegistry {
    @Volatile
    var previewTrackKey: String? = null
        private set

    @Volatile
    private var previewSplContent: String? = null

    @Volatile
    var hostPreviewInjected: Boolean = false
        private set

    @Volatile
    var onPlaybackChanged: (() -> Unit)? = null

    @Volatile
    var onPositionUpdated: ((Long) -> Unit)? = null

    @Volatile
    var onPlayingStateChanged: ((Boolean) -> Unit)? = null

    fun setPreview(audioPath: Path, splContent: String) {
        previewTrackKey = PathRules.normalizePathKey(audioPath.toString())
        previewSplContent = splContent
        hostPreviewInjected = false
    }

    fun clearPreview() {
        previewTrackKey = null
        previewSplContent = null
        hostPreviewInjected = false
    }

    fun isPreviewing(trackKey: String): Boolean {
        val current = previewTrackKey ?: return false
        return current == trackKey
    }

    fun isPreviewingTrackPath(rawPath: String): Boolean {
        val current = previewTrackKey ?: return false
        val norm = PathRules.normalizePathKey(rawPath)
        return norm.isNotEmpty() && norm == current
    }

    fun resolvePreviewLyrics(rawPath: String): String? {
        val targetKey = previewTrackKey ?: return null
        val content = previewSplContent ?: return null
        val norm = PathRules.normalizePathKey(rawPath)
        return if (norm.isNotEmpty() && norm == targetKey) {
            if (!hostPreviewInjected) {
                hostPreviewInjected = true
                TimingLog.info("草稿试听已注入 SPW 原生歌词加载流程")
            }
            content
        } else {
            null
        }
    }
}

@Extension
class LyricsTimingPlaybackExtension : PlaybackExtensionPoint {
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun updateLyrics(mediaItem: PlaybackExtensionPoint.MediaItem): String? =
        PlaybackBridgeRegistry.resolvePreviewLyrics(mediaItem.path)

    override fun onBeforeLoadLyrics(mediaItem: PlaybackExtensionPoint.MediaItem): String? =
        PlaybackBridgeRegistry.resolvePreviewLyrics(mediaItem.path)

    override fun onStateChanged(state: PlaybackExtensionPoint.State) {
        PlaybackBridgeRegistry.onPlaybackChanged?.invoke()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        PlaybackBridgeRegistry.onPlayingStateChanged?.invoke(isPlaying)
        if (!isPlaying) {
            PlaybackBridgeRegistry.onPlaybackChanged?.invoke()
        }
    }

    override fun onPositionUpdated(position: Long) {
        PlaybackBridgeRegistry.onPositionUpdated?.invoke(position)
    }
}

package dev.gaboron.spwlyrics.application

import dev.gaboron.spwlyrics.diagnostics.PluginLog

/** Retries transient host refresh failures after lyrics have already been persisted. */
internal class LyricsRefreshRetrier(
    private val bridge: LyricsRefreshBridge,
    private val notify: (String) -> Unit,
) {
    fun refresh(isCurrent: () -> Boolean) {
        repeat(REFRESH_ATTEMPTS) { attempt ->
            if (!isCurrent()) return
            if (runCatching(bridge::reloadCurrentLyrics).onFailure {
                PluginLog.taskFailure("刷新宿主歌词异常", it)
            }.getOrDefault(false)) return
            PluginLog.detail { "刷新宿主歌词未成功 第${attempt + 1}次" }
            if (attempt < REFRESH_ATTEMPTS - 1 && !pause()) return
        }
        if (isCurrent()) {
            PluginLog.warning("刷新宿主歌词重试失败")
            notify("歌词已缓存，请重新选曲。仍无法刷新时可在插件配置中导出日志。")
        }
    }

    private fun pause(): Boolean = try {
        Thread.sleep(RETRY_DELAY_MILLIS)
        true
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private companion object {
        const val REFRESH_ATTEMPTS = 2
        const val RETRY_DELAY_MILLIS = 150L
    }
}

@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.lyrics.timing

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.nio.file.Path

internal data class ReloadOutcome(
    val triggered: Boolean,
    val message: String
)

internal data class PreviewStartOutcome(
    val startedPlayback: Boolean,
    val switchedTrack: Boolean,
    val reloadTriggered: Boolean,
    val message: String
)

/**
 * 通过 SPW 1.20.0 PlaybackController -> PlaybackService -> PlaybackLyricsLoader.reload(trackId)
 * 触发当前播放曲目的原生歌词热重载，并在试听时按需自动起播目标曲目。
 */
internal object SpwLyricsReloadBridge {
    fun reloadIfCurrentlyPlaying(savedAudioPath: Path): ReloadOutcome {
        val current = runCatching { WorkshopApi.playback.getCurrentMediaItem() }.getOrNull()
            ?: return ReloadOutcome(false, "当前无正在播放曲目，已落盘等待下次播放加载")

        val currentPathNorm = PathRules.normalizePathKey(current.path)
        val savedPathNorm = PathRules.normalizePathKey(savedAudioPath.toString())
        if (currentPathNorm.isEmpty() || currentPathNorm != savedPathNorm) {
            return ReloadOutcome(false, "已落盘（非当前播放曲目，无需热重载）")
        }

        return invokeHostReload(current.id)
    }

    fun reloadCurrentTrack(): ReloadOutcome {
        val current = runCatching { WorkshopApi.playback.getCurrentMediaItem() }.getOrNull()
            ?: return ReloadOutcome(false, "当前没有正在播放的曲目")
        return invokeHostReload(current.id)
    }

    fun startOrReloadPreviewPlayback(
        trackId: String,
        title: String,
        artist: String,
        audioPath: Path
    ): PreviewStartOutcome {
        val current = runCatching { WorkshopApi.playback.getCurrentMediaItem() }.getOrNull()
        val targetNorm = PathRules.normalizePathKey(audioPath.toString())
        val currentNorm = current?.let { PathRules.normalizePathKey(it.path) }.orEmpty()

        if (current != null && currentNorm.isNotEmpty() && currentNorm == targetNorm) {
            val reload = invokeHostReload(current.id)
            val wasPlaying = runCatching { WorkshopApi.playback.isPlaying() }.getOrDefault(false)
            if (!wasPlaying) {
                runCatching { WorkshopApi.playback.play() }
            }
            return PreviewStartOutcome(
                startedPlayback = true,
                switchedTrack = false,
                reloadTriggered = reload.triggered,
                message = reload.message
            )
        }

        return runCatching {
            val controllerCls = Class.forName(SpwHostSymbols.PLAYBACK_CONTROLLER_CLASS)
            val controller = controllerCls.getField("INSTANCE").get(null)
                ?: error("PlaybackController.INSTANCE 为空")
            val piscesCls = Class.forName(SpwHostSymbols.PISCES_MEDIA_ITEM_CLASS)
            val ctor = piscesCls.getConstructor(
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java
            )
            val item = ctor.newInstance(
                trackId.ifBlank { targetNorm },
                title.ifBlank { audioPath.fileName?.toString().orEmpty() },
                artist,
                "",
                "",
                audioPath.toString()
            )
            controllerCls.getMethod(SpwHostSymbols.PLAYBACK_CONTROLLER_ADD_TO_PLAY_METHOD, piscesCls)
                .invoke(controller, item)
            runCatching { Thread.sleep(120L) }
            if (!runCatching { WorkshopApi.playback.isPlaying() }.getOrDefault(false)) {
                runCatching { WorkshopApi.playback.play() }
            }
            TimingLog.info("草稿试听已自动切换播放目标曲目：$title")
            PreviewStartOutcome(
                startedPlayback = true,
                switchedTrack = true,
                reloadTriggered = true,
                message = "已切换至《$title》并开始试听"
            )
        }.getOrElse { error ->
            TimingLog.warn("自动切换并播放试听曲目失败", error)
            PreviewStartOutcome(
                startedPlayback = false,
                switchedTrack = false,
                reloadTriggered = false,
                message = "请在 SPW 中手动播放《$title》以配合草稿试听"
            )
        }
    }

    fun isCurrentlyPlayingTrack(audioPath: Path): Boolean {
        val current = runCatching { WorkshopApi.playback.getCurrentMediaItem() }.getOrNull() ?: return false
        val currentNorm = PathRules.normalizePathKey(current.path)
        val targetNorm = PathRules.normalizePathKey(audioPath.toString())
        return currentNorm.isNotEmpty() && currentNorm == targetNorm
    }

    fun seekTo(positionMs: Long) {
        runCatching {
            WorkshopApi.playback.seekTo(positionMs.coerceAtLeast(0L))
            if (!WorkshopApi.playback.isPlaying()) {
                WorkshopApi.playback.play()
            }
        }
    }

    fun togglePlayPause(): Boolean = runCatching {
        val playing = WorkshopApi.playback.isPlaying()
        if (playing) {
            WorkshopApi.playback.pause()
            false
        } else {
            WorkshopApi.playback.play()
            true
        }
    }.getOrDefault(false)

    private fun invokeHostReload(mediaItemId: String): ReloadOutcome {
        if (mediaItemId.isBlank()) {
            return ReloadOutcome(false, "当前曲目缺少 ID，无法调用热重载")
        }
        return runCatching {
            val controllerCls = Class.forName(SpwHostSymbols.PLAYBACK_CONTROLLER_CLASS)
            val controller = controllerCls.getField("INSTANCE").get(null)
            val service = controllerCls.getMethod(SpwHostSymbols.PLAYBACK_SERVICE_GETTER).invoke(controller)
                ?: return ReloadOutcome(false, "宿主 PlaybackService 尚未就绪")
            val serviceCls = Class.forName(SpwHostSymbols.PLAYBACK_SERVICE_CLASS)
            val loader = serviceCls.getMethod(SpwHostSymbols.PLAYBACK_SERVICE_LYRICS_LOADER_ACCESSOR, serviceCls)
                .invoke(null, service)
                ?: return ReloadOutcome(false, "宿主 PlaybackLyricsLoader 尚未就绪")
            val loaderCls = Class.forName(SpwHostSymbols.PLAYBACK_LYRICS_LOADER_CLASS)
            loaderCls.getMethod(SpwHostSymbols.PLAYBACK_LYRICS_LOADER_RELOAD_METHOD, String::class.java)
                .invoke(loader, mediaItemId)
            TimingLog.info("已触发当前曲目歌词热重载")
            ReloadOutcome(true, "已触发 SPW 原生歌词热重载")
        }.getOrElse { error ->
            TimingLog.warn("触发宿主歌词热重载失败", error)
            ReloadOutcome(false, "已落盘，但热重载失败：${error.javaClass.simpleName}")
        }
    }
}

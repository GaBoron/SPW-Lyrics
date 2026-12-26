package dev.gaboron.spwlyrics.integration

import io.github.gaboron.spwhooks.lyrics.HostPlaybackClock

import com.xuncorp.spw.workshop.api.WorkshopApi
import dev.gaboron.spwlyrics.application.TimingPlayback
import dev.gaboron.spwlyrics.application.TimingPlaybackSnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

/** Public playback commands plus the exact clock and speed used by the host's lyric renderer. */
internal class SpwTimingPlayback(
    private val clock: HostPlaybackClock = HostPlaybackClock(),
) : TimingPlayback {
    override fun pauseForCalibration() { WorkshopApi.playback.pause() }
    private var checkedPaths: Pair<Path, String>? = null
    private val seekGeneration = AtomicLong()

    fun seeked() { seekGeneration.incrementAndGet() }

    override fun read(expectedPath: Path): TimingPlaybackSnapshot {
        val item = matching(expectedPath)
        val generation = seekGeneration.get()
        val reading = clock.readRequired()
        val playing = WorkshopApi.playback.isPlaying()
        val after = matching(expectedPath)
        check(item.id == after.id && item.path == after.path) { "宿主已切歌，请重新播放正在编辑的文件。" }
        check(generation == seekGeneration.get()) { "宿主正在跳转，请稍后重试。" }
        check(reading.positionMs >= 0 && reading.playbackSpeed.isFinite() && reading.playbackSpeed > 0) { "宿主播放时钟暂不可用。" }
        return TimingPlaybackSnapshot(item.id, item.path, reading.positionMs, item.duration, playing, reading.playbackSpeed, generation)
    }

    override fun play(expectedPath: Path) { matching(expectedPath); WorkshopApi.playback.play() }
    override fun pause(expectedPath: Path) { matching(expectedPath); WorkshopApi.playback.pause() }
    override fun seek(expectedPath: Path, positionMs: Long) {
        val item = matching(expectedPath)
        WorkshopApi.playback.seekTo(positionMs.coerceIn(0, item.duration.takeIf { it > 0 } ?: Long.MAX_VALUE))
    }
    override fun rate(expectedPath: Path, value: Float) {
        matching(expectedPath)
        require(value.isFinite() && value in .5f..2f) { "打轴倍速范围为 0.5× 到 2×。" }
        restoreRate(value)
    }

    override fun restoreRate(value: Float) {
        require(value.isFinite() && value > 0)
        clock.setRate(value)
    }

    private fun matching(expectedPath: Path): com.xuncorp.spw.workshop.api.PlaybackExtensionPoint.MediaItem {
        val item = WorkshopApi.playback.getCurrentMediaItem() ?: error("请先在 SPW 播放正在编辑的歌曲。")
        val pair = expectedPath to item.path
        if (checkedPaths != pair) {
            check(runCatching { Files.isSameFile(expectedPath, Path.of(item.path)) }.getOrDefault(false)) {
                "当前播放歌曲与编辑文件不同，请在 SPW 播放该文件后打轴。"
            }
            checkedPaths = pair
        }
        return item
    }
}

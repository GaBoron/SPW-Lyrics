package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.application.TimingAudioDecoder
import dev.gaboron.spwlyrics.domain.TimingPcm
import dev.gaboron.spwlyrics.diagnostics.PluginPerformance
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Decodes a bounded PCM window with the bundled FFmpeg. */
internal class SpwTimingAudioDecoder(
    private val ffmpeg: BundledFfmpeg,
    private val performance: PluginPerformance,
) : TimingAudioDecoder {
    private val lock = Any()
    private var active: AnalysisProcess? = null
    private var closed = false
    private val watchdog = Executors.newSingleThreadScheduledExecutor { Thread(it, "spw-lyrics-decode-timeout").apply { isDaemon = true } }

    override fun decode(path: Path, startMs: Long, durationMs: Long, cancelled: () -> Boolean): TimingPcm =
        performance.measure(PluginPerformance.Operation.DECODE) { decodeWindow(path, startMs, durationMs, cancelled) }

    private fun decodeWindow(path: Path, startMs: Long, durationMs: Long, cancelled: () -> Boolean): TimingPcm {
        require(startMs >= 0 && durationMs in 1000..60000)
        val request = synchronized(lock) {
            check(!closed) { "音频分析已关闭。" }
            check(active == null) { "音频分析仍在进行，请稍后重试。" }
            AnalysisProcess().also { active = it }
        }
        val timedOut = AtomicBoolean()
        fun checkActive() {
            check(!timedOut.get()) { "音频分析超时，请缩小时间窗后重试。" }
            if (request.stopped || cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
        }

        try {
            checkActive()
            val executable = ffmpeg.executable()
            checkActive()
            val deadline = synchronized(lock) {
                checkActive()
                watchdog.schedule({
                    timedOut.set(true)
                    request.stop()
                }, 25, TimeUnit.SECONDS)
            }
            try {
                val decoder = ProcessBuilder(
                    executable.toString(), "-nostdin", "-v", "error",
                    "-ss", (startMs / 1000.0).toString(), "-i", path.toAbsolutePath().toString(),
                    "-t", (durationMs / 1000.0).toString(), "-map", "0:a:0", "-vn", "-sn", "-dn",
                    "-ar", SAMPLE_RATE.toString(), "-ac", "1", "-f", "s16le", "pipe:1",
                ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                request.attach(decoder)

                val limit = (durationMs * SAMPLE_RATE * 2 / 1000).toInt()
                val output = ByteArrayOutputStream(limit)
                val chunk = ByteArray(8192)
                decoder.inputStream.use { input ->
                    while (true) {
                        checkActive()
                        // Keep checking cancellation while the child has not produced any PCM.
                        val available = input.available()
                        if (available == 0 && decoder.isAlive) {
                            Thread.sleep(10)
                            continue
                        }
                        val count = input.read(chunk, 0, if (available > 0) minOf(chunk.size, available) else chunk.size)
                        if (count < 0) break
                        check(output.size() + count <= limit + SAMPLE_RATE * 2) { "音频分析数据超过当前时间窗。" }
                        output.write(chunk, 0, count)
                    }
                }
                val exited = decoder.waitFor(5, TimeUnit.SECONDS)
                checkActive()
                check(exited && decoder.exitValue() == 0) { "音频解码失败，请确认文件可读且格式受支持。" }
                val bytes = output.toByteArray()
                val samples = FloatArray(bytes.size / 2) { i ->
                    ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort() / 32768f
                }
                checkActive()
                return TimingPcm(startMs, SAMPLE_RATE, samples)
            } finally {
                deadline.cancel(false)
            }
        } catch (error: IOException) {
            checkActive()
            throw IllegalStateException("内置音频解码器启动或读取失败，请检查文件和缓存目录权限后重试。", error)
        } finally {
            request.stop()
            synchronized(lock) { active = null }
        }
    }

    override fun cancel() {
        synchronized(lock) { active?.stop() }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            active?.stop()
            watchdog.shutdownNow()
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16000
    }
}

package dev.gaboron.spwlyrics.integration.generationengine

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.nio.file.Path

internal data class DecodedVocals(
    val vocals: FloatArray,
    val decodeMs: Long,
    val separateMs: Long,
    val separateBackend: dev.gaboron.spwlyrics.telemetry.TelemetryAiBackend = dev.gaboron.spwlyrics.telemetry.TelemetryAiBackend.UNKNOWN,
)

internal fun decodeVocals(
    audio: Path,
    ffmpeg: Path,
    models: Path,
    vocalSeparation: Boolean,
    job: GenerationJob,
    progress: (String) -> Unit,
): FloatArray = decodeVocalsTimed(audio, ffmpeg, models, vocalSeparation, job, progress).vocals

internal fun decodeVocalsTimed(
    audio: Path,
    ffmpeg: Path,
    models: Path,
    vocalSeparation: Boolean,
    job: GenerationJob,
    progress: (String) -> Unit,
): DecodedVocals {
    job.checkActive()
    val decodeStarted = System.nanoTime()
    progress("正在解码音频…")
    val decoder = ProcessBuilder(
        ffmpeg.toString(), "-nostdin", "-v", "error",
        "-i", audio.toAbsolutePath().toString(), "-map", "0:a:0", "-vn", "-sn", "-dn",
        "-ac", if (vocalSeparation) "2" else "1", "-ar", "44100",
        "-f", "s16le", "pipe:1",
    ).redirectError(ProcessBuilder.Redirect.DISCARD)
    val pcm = job.runProcess(decoder) { child ->
        child.outputStream.close()
        child.inputStream.use { PcmSamples.read(it, job) }
    }
    val decodeMs = (System.nanoTime() - decodeStarted) / 1_000_000L
    if (!vocalSeparation) return DecodedVocals(FloatArray(pcm.size) { pcm[it] }, decodeMs, 0L)
    val sepStarted = System.nanoTime()
    progress("正在分离人声…")
    val vocals = AcousticSession(models.resolve(GenerationModel.VOCALS.nameOnDisk), job).use { model ->
        DemucsVocals(job).separate(pcm, progress, model::predictVocals)
    }
    val sepMs = (System.nanoTime() - sepStarted) / 1_000_000L
    return DecodedVocals(vocals, decodeMs, sepMs, job.lastBackend)
}

/** Retain decoded s16le in blocks rather than copying an entire track into stereo float arrays. */
internal class PcmSamples private constructor(private val blocks: List<ShortBuffer>, val size: Int) {
    operator fun get(index: Int): Float = blocks[index / BLOCK][index % BLOCK] / 32768f

    companion object {
        private const val BLOCK = 65_536

        fun read(input: InputStream, job: GenerationJob): PcmSamples {
            val blocks = mutableListOf<ShortBuffer>()
            val limit = minOf(512L shl 20, Runtime.getRuntime().maxMemory() / 5)
            var bytes = 0L
            while (true) {
                job.checkActive()
                val block = input.readNBytes(BLOCK * 2)
                if (block.isEmpty()) break
                bytes += block.size
                check(bytes <= limit) { "音频过长，超出本地对齐可用的内存。" }
                check(block.size % 2 == 0) { "音频解码数据不完整。" }
                blocks += ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            }
            check(bytes > 0) { "未能解码音频，请检查文件是否损坏或格式受支持。" }
            return PcmSamples(blocks, (bytes / 2).toInt())
        }
    }
}

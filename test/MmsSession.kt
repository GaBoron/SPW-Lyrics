package dev.gaboron.spwlyrics.integration.generationengine

import java.nio.FloatBuffer
import java.nio.file.Path
import kotlin.math.sqrt

/** MMS-FA takes one 16 kHz waveform and returns a log probability for every frame and symbol. */
internal class MmsSession(models: Path, job: GenerationJob) : AutoCloseable {
    private val runtime = GenerationRuntime.current().prepareNativeDirectory(models.resolveSibling("runtime"), job)
    private val session = AcousticSession(models.resolve("model_int8.onnx"), runtime, job)

    fun predict(pcm: FloatArray): Array<FloatArray> {
        if (pcm.size < 400) return emptyArray() // receptive field of the convolutional frontend
        val normalized = normalizeWaveform(pcm)
        return session.predict(FloatBuffer.wrap(normalized), longArrayOf(1, pcm.size.toLong())) { output ->
            val shape = output.info.shape
            check(shape.size == 3 && shape[0] == 1L && shape[2] == 31L) { "逐字对齐模型输出与词表不匹配。" }
            val data = output.floatBuffer
            Array(shape[1].toInt()) {
                val frame = FloatArray(shape[2].toInt())
                data.get(frame)
                logSoftmax(frame)
                frame
            }
        }
    }

    override fun close() = session.close()
}

internal fun normalizeWaveform(pcm: FloatArray): FloatArray {
    val mean = pcm.average().toFloat()
    val variance = pcm.sumOf { ((it - mean) * (it - mean)).toDouble() } / pcm.size
    val deviation = sqrt(variance + 1e-7).toFloat()
    return FloatArray(pcm.size) { (pcm[it] - mean) / deviation }
}

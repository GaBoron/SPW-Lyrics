package dev.gaboron.spwlyrics.integration.generationengine

import ai.onnxruntime.OnnxTensor
import org.jtransforms.fft.FloatFFT_1D
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private const val SAMPLES = 343980
private const val OVERLAP = 44100
private const val STEP = SAMPLES - OVERLAP
// Ignore incomplete inverse-STFT support at internal joins. The adjacent chunk
// supplies these samples at full gain before the crossfade begins.
private const val EDGE = 2048
private const val FADE = OVERLAP - 2 * EDGE
private const val FFT = 4096
private const val HOP = 1024
private const val BINS = FFT / 2
private const val FRAMES = 336
private const val PLANE = BINS * FRAMES
private const val VOCAL = 3 // drums, bass, other, vocals

internal data class VocalEstimate(val time: FloatBuffer, val frequency: FloatBuffer)

internal fun AcousticSession.predictVocals(wave: FloatBuffer, spec: FloatBuffer): VocalEstimate {
    lateinit var vocals: VocalEstimate
    predictPair(wave, longArrayOf(1, 2, SAMPLES.toLong()), spec, longArrayOf(1, 4, BINS.toLong(), FRAMES.toLong())) { outputs ->
        val time = outputs.get("add_67").get() as OnnxTensor
        val frequency = outputs.get("output").get() as OnnxTensor
        check(time.info.shape.contentEquals(longArrayOf(1, 4, 2, SAMPLES.toLong())) &&
            frequency.info.shape.contentEquals(longArrayOf(1, 4, 4, BINS.toLong(), FRAMES.toLong()))) {
            "HTDemucs 人声分离输出尺寸不匹配。"
        }
        // getFloatBuffer copies native data, so these views outlive the session result.
        vocals = VocalEstimate(time.floatBuffer.slice(VOCAL * 2 * SAMPLES, 2 * SAMPLES),
            frequency.floatBuffer.slice(VOCAL * 4 * PLANE, 4 * PLANE))
    }
    return vocals
}

/** The embedded HTDemucs graph expects normalized complex bins plus planar stereo PCM. */
internal class DemucsVocals(private val job: GenerationJob) {
    private val fft = FloatFFT_1D(FFT.toLong())
    private val window = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / FFT)).toFloat() }
    private val work = FloatArray(FFT)
    private val frequency = FloatArray(SAMPLES)

    private fun buffer(size: Int) = ByteBuffer.allocateDirect(size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun separate(
        stereo: PcmSamples,
        progress: (String) -> Unit,
        predict: (FloatBuffer, FloatBuffer) -> VocalEstimate,
    ): FloatArray {
        require(stereo.size > 0 && stereo.size % 2 == 0)
        val mono = FloatArray(stereo.size / 2)
        val wave = buffer(2 * SAMPLES)
        val spec = buffer(4 * PLANE)
        val chunks = 1 + ((mono.size - SAMPLES).coerceAtLeast(0) + STEP - 1) / STEP
        for (chunk in 0 until chunks) {
            job.checkActive()
            val start = chunk * STEP
            val valid = minOf(SAMPLES, mono.size - start)
            for (channel in 0..1) {
                val base = channel * SAMPLES
                for (i in 0 until valid) wave.put(base + i, stereo[(start + i) * 2 + channel])
                for (i in valid until SAMPLES) wave.put(base + i, 0f)
                analyze(wave, spec, channel)
            }
            val vocals = predict(wave, spec)
            synthesize(vocals.frequency)
            for (i in 0 until valid) {
                val value = (vocals.time[i] + vocals.time[SAMPLES + i]) * 0.5f + frequency[i]
                check(value.isFinite()) { "人声分离模型返回了无效数值。" }
                val weight = when {
                    chunk > 0 && i < OVERLAP -> (i - EDGE).coerceIn(0, FADE).toFloat() / FADE
                    chunk < chunks - 1 && i >= STEP -> (SAMPLES - i - EDGE).coerceIn(0, FADE).toFloat() / FADE
                    else -> 1f
                }
                mono[start + i] += value * weight
            }
            progress("分离人声 · ${(chunk + 1) * 100 / chunks}%")
        }
        return mono
    }

    // Dropping two centred STFT frames cancels the centre padding. The remaining
    // 1.5 hops of reflection are also removed when placing the inverse frames.
    private fun analyze(wave: FloatBuffer, spec: FloatBuffer, channel: Int) {
        for (t in 0 until FRAMES) {
            if (t % 16 == 0) job.checkActive()
            val from = t * HOP - 3 * HOP / 2
            for (i in work.indices) {
                val n = from + i
                val reflected = when {
                    n < 0 -> -n
                    n >= SAMPLES -> 2 * SAMPLES - 2 - n
                    else -> n
                }
                work[i] = wave[channel * SAMPLES + reflected] * window[i]
            }
            fft.realForward(work)
            for (bin in 0 until BINS) {
                val index = channel * 2 * PLANE + bin * FRAMES + t
                spec.put(index, work[2 * bin] / 64f)
                spec.put(index + PLANE, if (bin == 0) 0f else work[2 * bin + 1] / 64f)
            }
        }
    }

    private fun synthesize(spec: FloatBuffer) {
        frequency.fill(0f)
        for (t in 0 until FRAMES) {
            if (t % 16 == 0) job.checkActive()
            for (bin in 0 until BINS) {
                val index = bin * FRAMES + t
                work[2 * bin] = (spec[index] + spec[index + 2 * PLANE]) * 0.5f
                work[2 * bin + 1] = (spec[index + PLANE] + spec[index + 3 * PLANE]) * 0.5f
            }
            work[1] = 0f // Nyquist bin omitted by HTDemucs.
            fft.realInverse(work, true)
            val from = t * HOP - 3 * HOP / 2
            // sqrt(4096) reverses normalization. Four shifted Hann squares sum to 1.5.
            for (i in maxOf(0, -from) until minOf(FFT, SAMPLES - from)) {
                frequency[from + i] += work[i] * window[i] * (64f / 1.5f)
            }
        }
    }
}

// Zero-phase 44.1 kHz → 16 kHz polyphase FIR. No quantization or encoder round trip
// before signal analysis. Kaiser β=5, ten zero crossings per side.
private const val UP = 160
private const val DOWN = 441
private const val RADIUS = 10 * DOWN
private val kernel by lazy {
    fun bessel(x: Double): Double {
        var term = 1.0
        var sum = term
        for (k in 1..20) {
            term *= x * x / (4.0 * k * k)
            sum += term
        }
        return sum
    }
    val taps = DoubleArray(RADIUS * 2 + 1) { i ->
        val distance = (i - RADIUS).toDouble()
        val x = PI * distance / DOWN
        val sinc = if (x == 0.0) 1.0 else sin(x) / x
        sinc * bessel(5.0 * sqrt(1.0 - distance * distance / (RADIUS * RADIUS)))
    }
    val gain = UP / taps.sum()
    FloatArray(taps.size) { (taps[it] * gain).toFloat() }
}

internal fun resampleVocals(mono: FloatArray, job: GenerationJob): FloatArray {
    val taps = kernel
    val size = ((mono.size.toLong() * UP + DOWN - 1) / DOWN).toInt()
    return FloatArray(size) { n ->
        if (n % 16_384 == 0) job.checkActive()
        val center = n.toLong() * DOWN
        val first = maxOf(0, ((center - RADIUS + UP - 1) / UP).toInt())
        val last = minOf(mono.lastIndex, ((center + RADIUS) / UP).toInt())
        var k = (center + RADIUS - first.toLong() * UP).toInt()
        var value = 0f
        for (i in first..last) {
            value += mono[i] * taps[k]
            k -= UP
        }
        value
    }
}

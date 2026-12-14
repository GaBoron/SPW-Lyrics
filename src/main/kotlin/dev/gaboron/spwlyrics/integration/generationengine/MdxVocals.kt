package dev.gaboron.spwlyrics.integration.generationengine

import org.jtransforms.fft.FloatFFT_1D
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Kim_Vocal_2 uses centred periodic Hann windows with unscaled real/imaginary stereo bins. */
internal class MdxVocals(private val job: GenerationJob) {
    private val fft = FloatFFT_1D(FFT_SIZE.toLong())
    private val window = FloatArray(FFT_SIZE) { hann(it, FFT_SIZE) }
    private val fade = FloatArray(FRAMES) { hann(it + 1, FRAMES + 1) }
    private val work = FloatArray(FFT_SIZE)

    fun separate(stereo: PcmSamples, progress: (String) -> Unit, predict: (FloatBuffer) -> FloatBuffer): FloatArray {
        require(stereo.size % 2 == 0) { "人声分离需要完整的双声道音频。" }
        val mono = FloatArray(stereo.size / 2)
        val frames = (mono.size + HOP - 1) / HOP + 1
        val last = maxOf(0, frames - FRAMES)
        val starts = (0..last step (FRAMES / 2)).toMutableList()
        if (starts.last() != last) starts += last
        val weights = FloatArray(frames)
        for (start in starts) {
            for (t in 0 until minOf(FRAMES, frames - start)) weights[start + t] += fade[t]
        }

        // Keep just one model window in memory. Blend overlapping predictions directly
        // into mono: channel averaging and inverse STFT are both linear.
        val spectrum = ByteBuffer.allocateDirect(4 * PLANE * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for ((i, start) in starts.withIndex()) {
            job.checkActive()
            val valid = minOf(FRAMES, frames - start)
            for (t in 0 until valid) {
                if (t % 16 == 0) job.checkActive()
                val from = (start + t) * HOP - FFT_SIZE / 2
                analyze(stereo, from, 0, spectrum, t)
                analyze(stereo, from, 1, spectrum, t)
            }
            val vocals = predict(spectrum)
            check(vocals.remaining() == 4 * PLANE) { "人声分离模型输出尺寸不匹配。" }
            for (t in 0 until valid) {
                if (t % 16 == 0) job.checkActive()
                val from = (start + t) * HOP - FFT_SIZE / 2
                synthesize(vocals, t, mono, from, fade[t] / weights[start + t])
            }
            progress("分离人声 · ${(i + 1) * 100 / starts.size}%")
        }
        normalizeOverlap(mono, frames)
        return resampleVocals(mono, job)
    }

    private fun analyze(stereo: PcmSamples, from: Int, channel: Int, target: FloatBuffer, t: Int) {
        val samples = stereo.size / 2
        for (i in work.indices) {
            val index = from + i
            work[i] = if (index in 0 until samples) stereo[index * 2 + channel] * window[i] else 0f
        }
        fft.realForward(work)
        val base = channel * 2 * PLANE + t
        for (bin in 0 until BINS) {
            val offset = base + bin * FRAMES
            target.put(offset, work[2 * bin])
            // JTransforms packs the real Nyquist coefficient into the imaginary DC slot.
            target.put(offset + PLANE, if (bin == 0) 0f else work[2 * bin + 1])
        }
    }

    private fun synthesize(vocals: FloatBuffer, t: Int, mono: FloatArray, from: Int, gain: Float) {
        work.fill(0f, 2 * BINS)
        for (bin in 0 until BINS) {
            val offset = bin * FRAMES + t
            work[2 * bin] = (vocals[offset] + vocals[offset + 2 * PLANE]) * 0.5f
            work[2 * bin + 1] = (vocals[offset + PLANE] + vocals[offset + 3 * PLANE]) * 0.5f
        }
        work[1] = 0f
        fft.realInverse(work, true)
        for (i in maxOf(0, -from) until minOf(FFT_SIZE, mono.size - from)) {
            mono[from + i] += work[i] * window[i] * gain
        }
    }

    private fun normalizeOverlap(mono: FloatArray, frames: Int) {
        // Interior weights repeat every hop; at the track edges only real frames contribute.
        val periodic = FloatArray(HOP)
        for (i in window.indices) periodic[i % HOP] += window[i] * window[i]
        for (i in mono.indices) {
            if (i % 65_536 == 0) job.checkActive()
            val sample = i + FFT_SIZE / 2
            var weight = periodic[sample % HOP]
            if (sample < FFT_SIZE || sample >= frames * HOP) {
                weight = 0f
                val first = maxOf(0, (sample - FFT_SIZE + HOP) / HOP)
                for (frame in first..minOf(sample / HOP, frames - 1)) {
                    val w = window[sample - frame * HOP]
                    weight += w * w
                }
            }
            mono[i] /= weight
        }
    }

    private companion object {
        const val FFT_SIZE = 7680
        const val BINS = 3072
        const val FRAMES = 256
        const val HOP = 1024
        const val PLANE = BINS * FRAMES
        fun hann(i: Int, length: Int) = (0.5 - 0.5 * cos(2 * PI * i / length)).toFloat()
    }
}

// Zero-phase 44.1 kHz → 16 kHz polyphase FIR. No quantization or encoder round trip
// between MDX and MMS. Kaiser β=5, ten zero crossings per side.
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

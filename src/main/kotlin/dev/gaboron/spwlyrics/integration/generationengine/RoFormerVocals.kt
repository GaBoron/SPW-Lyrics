package dev.gaboron.spwlyrics.integration.generationengine

import org.jtransforms.fft.FloatFFT_1D
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** T801 predicts complex masks in frequency-major, interleaved stereo order. */
internal class RoFormerVocals(private val job: GenerationJob) {
    private val fft = FloatFFT_1D(N.toLong())
    private val window = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / N)).toFloat() }
    private val work = FloatArray(N)
    private val norm = FloatArray(CHUNK).also { weights ->
        for (t in 0 until FRAMES) for (i in window.indices) {
            val n = t * HOP + i - N / 2
            if (n in weights.indices) weights[n] += window[i] * window[i]
        }
    }

    fun separate(stereo: PcmSamples, progress: (String) -> Unit, predict: (FloatBuffer) -> FloatBuffer): FloatArray {
        require(stereo.size > 0 && stereo.size % 2 == 0)
        val mono = FloatArray(stereo.size / 2)
        val spectrum = ByteBuffer.allocateDirect(SIZE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val chunks = separationChunks(mono.size)
        for (chunk in 0 until chunks) {
            val start = chunk * STEP
            for (t in 0 until FRAMES) {
                if (t % 16 == 0) job.checkActive()
                for (channel in 0..1) {
                    for (i in work.indices) {
                        val local = reflect(t * HOP + i - N / 2, CHUNK)
                        val source = reflect(start + local, mono.size)
                        work[i] = stereo[source * 2 + channel] * window[i]
                    }
                    fft.realForward(work)
                    for (bin in 0..N / 2) {
                        val index = ((bin * 2 + channel) * FRAMES + t) * 2
                        spectrum.put(index, work[if (bin == N / 2) 1 else bin * 2])
                        spectrum.put(index + 1, if (bin == 0 || bin == N / 2) 0f else work[bin * 2 + 1])
                    }
                }
            }
            val mask = predict(spectrum)
            check(mask.remaining() == SIZE) { "人声分离模型输出尺寸不匹配。" }
            for (t in 0 until FRAMES) {
                if (t % 16 == 0) job.checkActive()
                work.fill(0f)
                for (bin in 0..N / 2) for (channel in 0..1) {
                    val index = ((bin * 2 + channel) * FRAMES + t) * 2
                    val re = spectrum[index]
                    val im = spectrum[index + 1]
                    val x = mask[index]
                    val y = mask[index + 1]
                    check(x.isFinite() && y.isFinite()) { "人声分离模型返回了无效数值。" }
                    work[if (bin == N / 2) 1 else bin * 2] += (re * x - im * y) * 0.5f
                    if (bin in 1 until N / 2) work[bin * 2 + 1] += (im * x + re * y) * 0.5f
                }
                fft.realInverse(work, true)
                for (i in work.indices) {
                    val n = t * HOP + i - N / 2
                    if (n !in norm.indices || start + n !in mono.indices) continue
                    val weight = when {
                        chunk > 0 && n < FADE -> n.toFloat() / FADE
                        chunk < chunks - 1 && n >= STEP -> (CHUNK - n).toFloat() / FADE
                        else -> 1f
                    }
                    mono[start + n] += work[i] * window[i] * weight / norm[n]
                }
            }
            progress("分离人声 · ${(chunk + 1) * 100L / chunks}%")
        }
        return mono
    }

    private fun reflect(index: Int, size: Int): Int {
        if (size == 1) return 0
        if (index in 0 until size) return index
        val period = 2 * (size - 1)
        val position = Math.floorMod(index, period)
        return minOf(position, period - position)
    }

    companion object {
        const val N = 2048
        const val HOP = 441
        const val FRAMES = 801
        const val SIZE = 2050 * FRAMES * 2
        const val CHUNK = HOP * (FRAMES - 1)
        // The fixed graph still sees eight seconds. Share one second at each join.
        private const val FADE = 44_100
        private const val STEP = CHUNK - FADE

        fun separationChunks(samples: Int) = 1 + (samples - CHUNK).coerceAtLeast(0).let {
            (it + STEP - 1) / STEP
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

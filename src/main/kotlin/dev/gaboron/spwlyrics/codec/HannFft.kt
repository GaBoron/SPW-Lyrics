package dev.gaboron.spwlyrics.codec

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** One workspace per analysis. The next frame overwrites both output arrays. */
internal class HannFft(private val size: Int) {
    init {
        require(size >= 2 && size.countOneBits() == 1)
    }

    val real = DoubleArray(size)
    val imaginary = DoubleArray(size)
    private val window = DoubleArray(size) { .5 - .5 * cos(2 * PI * it / (size - 1)) }
    val amplitudeScale = 2 / window.sum()
    private val reversed = IntArray(size) { Integer.reverse(it) ushr (32 - size.countTrailingZeroBits()) }

    // Stage half-width h uses slots [h, 2h). Preserve the original angle calculation per stage.
    private val cosine = DoubleArray(size)
    private val sine = DoubleArray(size)

    init {
        var half = 1
        while (half < size) {
            val angle = -2 * PI / (2 * half)
            for (k in 0 until half) {
                cosine[half + k] = cos(angle * k)
                sine[half + k] = sin(angle * k)
            }
            half *= 2
        }
    }

    fun transform(samples: FloatArray, center: Int) {
        val start = center - size / 2
        for (i in window.indices) {
            real[reversed[i]] = samples.getOrElse(start + i) { 0f } * window[i]
        }
        imaginary.fill(0.0)
        var half = 1
        while (half < size) {
            for (offset in 0 until size step (2 * half)) {
                for (k in 0 until half) {
                    val a = offset + k
                    val b = a + half
                    val c = cosine[half + k]
                    val s = sine[half + k]
                    val r = real[b] * c - imaginary[b] * s
                    val im = real[b] * s + imaginary[b] * c
                    real[b] = real[a] - r
                    imaginary[b] = imaginary[a] - im
                    real[a] += r
                    imaginary[a] += im
                }
            }
            half *= 2
        }
    }
}

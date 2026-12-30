package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.TimingPcm
import dev.gaboron.spwlyrics.domain.TimingSpectrum
import kotlin.math.*

/** Windowed STFT, independent of decoding, the host and Compose. */
internal object TimingSpectrumAnalysis {
    const val FFT_SIZE = 1024
    const val BANDS = 128
    fun analyze(pcm: TimingPcm, cancelled: () -> Boolean = { false }): TimingSpectrum {
        require(pcm.sampleRate > 0 && pcm.samples.isNotEmpty()) { "此时间段没有可分析的音频。" }
        val hop = maxOf(128, ceil(pcm.samples.size / 2000.0).toInt())
        val columns = (pcm.samples.size + hop - 1) / hop
        val levels = ByteArray(columns * BANDS)
        val peaks = FloatArray(columns)
        val fft = HannFft(FFT_SIZE)
        val frequencies = IntArray(BANDS) { band ->
            (20 * exp(ln(pcm.sampleRate / 40.0) * band / (BANDS - 1)) * FFT_SIZE / pcm.sampleRate).roundToInt().coerceIn(1, FFT_SIZE / 2)
        }
        repeat(columns) { column ->
            if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
            val center = column * hop
            fft.transform(pcm.samples, center)
            var previousBin = -1
            var level: Byte = 0
            repeat(BANDS) { band ->
                val bin = frequencies[band]
                if (bin != previousBin) {
                    previousBin = bin
                    val amplitude = hypot(fft.real[bin], fft.imaginary[bin]) * fft.amplitudeScale
                    val decibels = 20 * log10(maxOf(amplitude, 1e-6))
                    level = (((decibels + 90) / 75).coerceIn(0.0, 1.0) * 255).roundToInt().toByte()
                }
                levels[(BANDS - 1 - band) * columns + column] = level
            }
            for (i in center until minOf(center + hop, pcm.samples.size)) peaks[column] = maxOf(peaks[column], abs(pcm.samples[i]))
        }
        return TimingSpectrum(pcm.startMs, (pcm.samples.size * 1000L / pcm.sampleRate).coerceAtLeast(1), columns, BANDS, levels, peaks)
    }
}

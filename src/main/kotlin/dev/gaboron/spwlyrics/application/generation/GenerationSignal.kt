package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.codec.TimingSpectrumAnalysis
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Soft, uncalibrated evidence in [0, 1] on the source clock. Only the selected 16 kHz mono
 * stream enters this analysis. Keep compact summaries, not the PCM or a song-sized spectrum.
 */
internal class GenerationSignal private constructor(size: Int, private val durationMs: Long) {
    private val active = FloatArray(size)
    private val periodic = FloatArray(size)
    private val pitch = FloatArray(size)
    private val change = FloatArray(size)
    private val trust = FloatArray(size)
    private val attacks = FloatArray(size + 1)
    private val releases = FloatArray(size + 1)
    private val rests = DoubleArray(size + 1)

    fun activity(ms: Long) = active.at(ms)
    fun voicing(ms: Long) = periodic.at(ms)
    fun pitchHz(ms: Long) = pitch.at(ms)
    fun flux(ms: Long) = change.at(ms)
    fun reliability(ms: Long) = trust.at(ms)
    fun onset(ms: Long) = attacks.boundary(ms)
    fun offset(ms: Long) = releases.boundary(ms)

    private fun FloatArray.at(ms: Long) =
        if (ms in 0 until durationMs) this[(ms / STEP_MS).toInt()].toDouble() else 0.0

    // A model frame may straddle a short attack. Taper the adjacent evidence, never snap time.
    private fun FloatArray.boundary(ms: Long): Double {
        if (ms !in 0..durationMs) return 0.0
        val i = (ms / STEP_MS).toInt()
        val fraction = (ms % STEP_MS).toDouble() / STEP_MS
        return this[i] * (1 - fraction) + getOrElse(i + 1) { 0f } * fraction
    }

    /** Mean silence/breath evidence over [startMs, endMs), including fractional frames. */
    fun pause(startMs: Long, endMs: Long): Double {
        val from = maxOf(0, startMs)
        val to = minOf(durationMs, endMs)
        if (from >= to) return 0.0
        fun integral(ms: Long): Double {
            val i = (ms / STEP_MS).toInt()
            if (i == rests.lastIndex) return rests[i]
            return rests[i] + (rests[i + 1] - rests[i]) * (ms % STEP_MS) / STEP_MS
        }
        return ((integral(to) - integral(from)) * STEP_MS / (to - from)).coerceIn(0.0, 1.0)
    }

    companion object {
        private const val STEP_MS = 10
        private const val HOP = 16 * STEP_MS

        fun analyze(pcm: FloatArray, isolated: Boolean, checkActive: () -> Unit = {}): GenerationSignal {
            checkActive()
            val size = ((pcm.size.toLong() + HOP - 1) / HOP).toInt()
            val signal = GenerationSignal(size, (pcm.size + 8L) / 16)
            val rms = FloatArray(size)
            val spectrum = VocalSpectrum()
            val fricative = FloatArray(size)
            val vowelShift = FloatArray(size)
            for (i in rms.indices) {
                if (i % 32 == 0) checkActive()
                val from = i * HOP
                val count = minOf(HOP, pcm.size - from)
                var power = 0.0
                for (j in from until from + count) {
                    val sample = pcm[j].toDouble()
                    power += sample * sample
                }
                require(power.isFinite()) { "音频样本无效。" }
                rms[i] = sqrt(power / count).toFloat()
                spectrum.measure(pcm, from + count / 2)
                signal.pitch[i] = spectrum.pitchHz
                signal.periodic[i] = spectrum.voicing
                signal.change[i] = spectrum.flux
                fricative[i] = spectrum.brightness
                vowelShift[i] = spectrum.formantShift
            }
            signal.score(rms, fricative, vowelShift, isolated, checkActive)
            return signal
        }
    }

    private fun score(
        rms: FloatArray, fricative: FloatArray, vowelShift: FloatArray, isolated: Boolean, checkActive: () -> Unit,
    ) {
        if (rms.isEmpty()) return
        // Bound percentile work for long recordings. Avoid treating a sustained note as background.
        val sampleSize = minOf(8192, rms.size)
        val sample = FloatArray(sampleSize) { rms[(it.toLong() * rms.size / sampleSize).toInt()] }
        sample.sort()
        val loud = maxOf(1e-5f, sample[sample.size * 95 / 100], sample.last() * .12f)
        val floor = maxOf(1e-6f, loud * .012f, minOf(loud * .25f, sample[sample.size / 10] * 1.3f))
        val span = ln(loud / floor)
        fun level(value: Float) = (ln(maxOf(floor, value) / floor) / span).coerceIn(0f, 1f)
        fun energy(i: Int) = rms.getOrElse(i) { 0f }
        for (i in rms.indices) {
            if (i % 128 == 0) checkActive()
            var power = 0.0
            for (j in i - 2..i + 2) power += energy(j).toDouble() * energy(j)
            val local = sqrt(power / 5).toFloat()
            val short = level(rms[i])
            active[i] = .75f * short + .25f * level(local)
            periodic[i] *= short
            if (periodic[i] < .25f) pitch[i] = 0f
            change[i] *= short
            // A one-frame burst with no neighbouring support is weak evidence, particularly
            // after separation. This does not require access to the discarded mixture.
            val support = maxOf(energy(i - 1), energy(i + 1))
            val burst = short * (1f - 3f * support / maxOf(floor, rms[i])).coerceIn(0f, 1f)
            trust[i] = if (isolated) 1f - .85f * burst else .55f + .2f * periodic[i] - .35f * burst
            fricative[i] *= minOf(1f, short * 3f)
            val breath = (1f - periodic[i]) * fricative[i] * (1f - short)
            rests[i + 1] = rests[i] + (1f - active[i]) + .5f * breath * active[i]
        }
        for (i in attacks.indices) {
            if (i % 128 == 0) checkActive()
            val before = energy(i - 1)
            val after = energy(i)
            val delta = (after - before) / maxOf(floor, before, after)
            val left = maxOf(0, i - 2)
            val right = minOf(i + 1, rms.lastIndex)
            val voiced = minOf(periodic[left], periodic[right])
            val jump = abs(pitch[left] - pitch[right]) / maxOf(1f, pitch[left], pitch[right])
            val transition = if (i in 1..rms.lastIndex) {
                voiced * maxOf(vowelShift[i], minOf(1f, jump * 4))
            } else 0f
            // Competing cues, not additive votes for the same edge. Only promote a bright
            // unvoiced attack when a voiced nucleus follows within 100 ms.
            if (i < rms.size) {
                var nucleus = 0f
                for (j in i + 1..minOf(i + 10, rms.lastIndex)) nucleus = maxOf(nucleus, periodic[j])
                val hiss = maxOf(0f, fricative[i] - fricative.getOrElse(i - 1) { 0f }) * nucleus
                val rise = maxOf(0f, delta) * active[i]
                attacks[i] = trust[i] * maxOf(rise, change[i] * .6f, transition * .5f, hiss * .8f)
            }
            if (i > 0) {
                val fall = maxOf(0f, -delta) * active[i - 1]
                releases[i] = trust[i - 1] * maxOf(fall * (1f - .7f * voiced), transition * .5f)
            }
        }
    }
}

/** Scratch reused across 10 ms hops. Pitch and formants are proxies, not transcribed notes. */
private class VocalSpectrum {
    var pitchHz = 0f
    var voicing = 0f
    var flux = 0f
    var brightness = 0f
    var formantShift = 0f
    private val real = DoubleArray(256)
    private val imaginary = DoubleArray(real.size)
    private val window = DoubleArray(real.size) { .5 - .5 * cos(2 * PI * it / (real.size - 1)) }
    private val previous = DoubleArray(real.size / 2)
    private val wave = DoubleArray(160)
    private val correlations = DoubleArray(64)
    private var first = 0.0
    private var second = 0.0

    fun measure(pcm: FloatArray, center: Int) {
        for (i in real.indices) real[i] = window[i] * pcm.getOrElse(center - real.size / 2 + i) { 0f }
        imaginary.fill(0.0)
        TimingSpectrumAnalysis.fft(real, imaginary)
        var total = 0.0
        var treble = 0.0
        for (k in 1 until previous.size) {
            val power = real[k] * real[k] + imaginary[k] * imaginary[k]
            total += power
            if (k >= 56) treble += power // 3.5–8 kHz
            real[k] = sqrt(power)
        }
        val norm = sqrt(maxOf(total, 1e-12))
        brightness = (sqrt(treble) / norm).toFloat()
        var positive = 0.0
        for (k in 1 until previous.size) {
            val magnitude = real[k] / norm
            val rise = maxOf(0.0, magnitude - previous[k])
            positive += rise * rise
            previous[k] = magnitude
        }
        flux = sqrt(positive).toFloat().coerceAtMost(1f)
        // Amplitude-weighted centres in the F1/F2 regions; the caller gates shifts by voicing.
        val low = centroid(4, 16)
        val high = centroid(16, 48)
        formantShift = minOf(1.0, abs(first - low) / 6 + abs(second - high) / 16).toFloat()
        first = low
        second = high
        estimatePitch(pcm, center)
    }

    private fun centroid(from: Int, to: Int): Double {
        var moment = 0.0
        var weight = 0.0
        for (k in from until to) {
            moment += previous[k] * k
            weight += previous[k]
        }
        return moment / (weight + .02)
    }

    // Box-filter to 4 kHz, then use the first strong normalized autocorrelation maximum
    // over 40 ms (roughly 65–800 Hz). Avoid choosing integer multiples of the period.
    private fun estimatePitch(pcm: FloatArray, center: Int) {
        var mean = 0.0
        for (i in wave.indices) {
            val start = center - 320 + i * 4
            var sum = 0.0
            for (j in start until start + 4) sum += pcm.getOrElse(j) { 0f }
            wave[i] = sum
            mean += sum
        }
        mean /= wave.size
        for (i in wave.indices) wave[i] -= mean
        var best = 0.0
        for (lag in 4..63) {
            var cross = 0.0
            var power = 0.0
            for (j in lag until wave.size) {
                val a = wave[j]
                val b = wave[j - lag]
                cross += a * b
                power += a * a + b * b
            }
            correlations[lag] = 2 * cross / (power + 1e-10)
            best = maxOf(best, correlations[lag])
        }
        pitchHz = 0f
        voicing = 0f
        for (lag in 5..62) {
            val c = correlations[lag]
            val l = correlations[lag - 1]
            val r = correlations[lag + 1]
            if (c <= l || c < r) continue
            val shift = .5 * (r - l) / (2 * c - l - r)
            val strength = c + .25 * shift * (r - l)
            if (strength < maxOf(.35, best * .9)) continue
            pitchHz = (4000 / (lag + shift)).toFloat()
            voicing = ((strength.toFloat() - .35f) / .65f).coerceIn(0f, 1f) * (1f - brightness)
            break
        }
    }
}

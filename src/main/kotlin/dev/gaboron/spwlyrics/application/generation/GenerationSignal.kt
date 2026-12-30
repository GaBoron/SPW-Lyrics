package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.codec.HannFft
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Soft, uncalibrated evidence in [0, 1] (except pitch in Hz) on the source clock. Only the selected 16 kHz mono
 * stream enters this analysis. Keep compact summaries, not the PCM or a song-sized spectrum.
 */
internal class GenerationSignal private constructor(size: Int, private val durationMs: Long) {
    private val active = FloatArray(size)
    private val periodic = FloatArray(size)
    private val pitch = FloatArray(size)
    private val change = FloatArray(size)
    private val vowels = FloatArray(size)
    private val breaths = FloatArray(size)
    private val trust = FloatArray(size)
    private val attacks = FloatArray(size + 1)
    private val releases = FloatArray(size + 1)
    private val rests = DoubleArray(size + 1)

    fun activity(ms: Long) = active.at(ms)
    fun voicing(ms: Long) = periodic.at(ms)
    fun pitchHz(ms: Long) = pitch.at(ms)
    fun flux(ms: Long) = change.at(ms)
    fun formantShift(ms: Long) = vowels.at(ms)
    fun breath(ms: Long) = breaths.at(ms)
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
            val signal = GenerationSignal(size, pcm.size / 16L)
            val rms = FloatArray(size)
            val spectrum = VocalSpectrum()
            val fricative = FloatArray(size)
            val decay = FloatArray(size)
            for (i in rms.indices) {
                if (i % 32 == 0) checkActive()
                val from = i * HOP
                val count = minOf(HOP, pcm.size - from)
                var power = 0.0
                var clipped = 0
                for (j in from until from + count) {
                    val sample = pcm[j].toDouble()
                    power += sample * sample
                    if (abs(sample) >= .999) clipped++
                }
                require(power.isFinite()) { "音频样本无效。" }
                rms[i] = sqrt(power / count).toFloat()
                spectrum.measure(pcm, from + count / 2)
                signal.pitch[i] = spectrum.pitchHz
                signal.periodic[i] = spectrum.voicing
                signal.change[i] = spectrum.flux
                fricative[i] = spectrum.brightness
                signal.vowels[i] = spectrum.formantShift
                signal.breaths[i] = spectrum.spread
                decay[i] = spectrum.decay
                signal.trust[i] = 1f - .6f * minOf(1f, 5f * clipped / count)
            }
            signal.score(rms, fricative, decay, isolated, checkActive)
            return signal
        }
    }

    private fun score(
        rms: FloatArray, fricative: FloatArray, decay: FloatArray, isolated: Boolean, checkActive: () -> Unit,
    ) {
        if (rms.isEmpty()) return
        // Bound percentile work for long recordings. Avoid treating a sustained note as background.
        val sampleSize = minOf(8192, rms.size)
        val sample = FloatArray(sampleSize) { rms[(it.toLong() * rms.size / sampleSize).toInt()] }
        sample.sort()
        val loud = maxOf(1e-5f, sample[sample.lastIndex * 95 / 100], sample.last() * .12f)
        val floor = maxOf(1e-6f, loud * .012f, minOf(loud * .25f, sample[sample.lastIndex / 10] * 1.3f))
        val span = ln(loud / floor)
        fun level(value: Float) = (ln(maxOf(floor, value) / floor) / span).coerceIn(0f, 1f)
        fun energy(i: Int) = rms.getOrElse(i) { 0f }
        fun window(from: Int, until: Int): Float {
            val a = maxOf(0, from)
            val b = minOf(rms.size, until)
            if (a >= b) return 0f
            var power = 0.0
            for (j in a until b) power += rms[j].toDouble() * rms[j]
            return sqrt(power / (b - a)).toFloat()
        }
        // B01: combine 10/50/190 ms RMS; a quiet frame is not automatically a pause.
        for (i in rms.indices) {
            if (i % 128 == 0) checkActive()
            val short = level(rms[i])
            val local = level(window(i - 2, i + 3))
            val phrase = level(window(i - 9, i + 10))
            active[i] = .7f * short + .25f * local + .05f * phrase
            periodic[i] *= minOf(1f, short * 2f)
            if (periodic[i] < .25f) pitch[i] = 0f
            fricative[i] *= minOf(1f, short * 3f)
            val spread = breaths[i]
            // B08: broadband air between voiced passages, not every high-frequency transient.
            val air = maxOf(.25f * fricative[i], spread * (1f + fricative[i]))
            breaths[i] = air.coerceAtMost(1f) * (1f - periodic[i]) * (1f - short) * minOf(1f, 3f * short)
            // B10: compare each frame with its immediate neighbours in the selected stream.
            // Reject neither a real consonant nor a pause solely because it is brief.
            val adjacent = maxOf(energy(i - 1), energy(i + 1))
            val burst = short * (1f - 3f * adjacent / maxOf(floor, rms[i])).coerceIn(0f, 1f)
            val sides = minOf(energy(i - 1), energy(i + 1))
            val hole = minOf(1f, 1.5f * level(sides)) * (1f - 5f * rms[i] / maxOf(floor, sides)).coerceIn(0f, 1f)
            // A spectrum appearing and disappearing within one hop is less trustworthy.
            val flicker = short * minOf(change[i], decay.getOrElse(i + 1) { 0f }) * (1f - periodic[i])
            val artifact = maxOf(burst, hole, .7f * flicker)
            trust[i] *= if (isolated) 1f - .85f * artifact else .55f + .2f * periodic[i] - .35f * artifact
            change[i] *= short
            val gap = 1f - active[i] + .5f * breaths[i] * active[i]
            rests[i + 1] = rests[i] + gap * (1f - .65f * hole)
        }
        for (i in attacks.indices) {
            if (i % 128 == 0) checkActive()
            val before = energy(i - 1)
            val after = energy(i)
            val fast = (after - before) / maxOf(floor, before, after)
            val prior = window(i - 4, i)
            val next = window(i, i + 4)
            val slow = (next - prior) / maxOf(floor, prior, next)
            val left = maxOf(0, i - 2)
            val right = minOf(i + 1, rms.lastIndex)
            val voiced = minOf(periodic[left], periodic[right])
            val jump = if (pitch[left] == 0f || pitch[right] == 0f) 0f else
                abs(pitch[left] - pitch[right]) / maxOf(pitch[left], pitch[right])
            val transition = if (i in 1..rms.lastIndex) {
                vowels[i] *= voiced
                maxOf(vowels[i], voiced * minOf(1f, jump * 4))
            } else 0f
            // B02/B03: evidence competes within an edge. Never sum several votes for one change.
            val confidence = minOf(trust.getOrElse(i - 1) { 1f }, trust.getOrElse(i) { 1f })
            if (i < rms.size) {
                // B09: a high-band onset leading to a voiced nucleus within 100 ms.
                var nucleus = 0f
                for (j in i + 1..minOf(i + 10, rms.lastIndex)) nucleus = maxOf(nucleus, periodic[j])
                val hiss = maxOf(0f, fricative[i] - fricative.getOrElse(i - 1) { 0f }) * nucleus
                val rise = maxOf(0f, fast, .55f * slow) * minOf(active[i], level(after) * 2) * (1f - .6f * voiced)
                attacks[i] = confidence * maxOf(rise, change[i] * .6f, transition * .5f, hiss * .8f)
            }
            if (i > 0) {
                val fall = maxOf(0f, -fast, -.55f * slow) * minOf(active[i - 1], level(before) * 2)
                val loss = decay.getOrElse(i) { 0f } * level(before)
                val end = maxOf(fall, .45f * loss) * (1f - .7f * voiced)
                releases[i] = confidence * maxOf(end, transition * .5f)
            }
        }
    }
}

/** Reuse one analysis workspace for all 10 ms hops. */
private class VocalSpectrum {
    var pitchHz = 0f
    var voicing = 0f
    var flux = 0f
    var decay = 0f
    var spread = 0f
    var brightness = 0f
    var formantShift = 0f
    private val fft = HannFft(256)
    private val previous = DoubleArray(fft.real.size / 2)
    private val wave = DoubleArray(160)
    private val filtered = DoubleArray(wave.size)
    private var previousCenter = -1
    private val correlations = DoubleArray(64)
    private val resonances = VocalResonances()
    // Windowed-sinc low-pass before 4:1 decimation, to keep sibilants out of the F0 band.
    private val lowPass = DoubleArray(21) { i ->
        val x = PI * (i - 10)
        (if (x == 0.0) .175 else kotlin.math.sin(.175 * x) / x) * (.54 - .46 * cos(PI * i / 10))
    }

    fun measure(pcm: FloatArray, center: Int) {
        fft.transform(pcm, center)
        val real = fft.real
        val imaginary = fft.imaginary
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
        var negative = 0.0
        var sum = 0.0
        for (k in 1 until previous.size) {
            val magnitude = real[k] / norm
            sum += magnitude
            val difference = magnitude - previous[k]
            if (difference > 0) positive += difference * difference else negative += difference * difference
            previous[k] = magnitude
        }
        flux = sqrt(positive).toFloat().coerceAtMost(1f)
        decay = sqrt(negative).toFloat().coerceAtMost(1f)
        // Effective fraction of occupied bins: broadband breath vs a narrow tonal residual.
        spread = (sum * sum / (previous.size - 1)).coerceIn(0.0, 1.0).toFloat()
        estimatePitch(pcm, center)
        formantShift = resonances.shift(pcm, center, voicing)
    }

    // Use the first strong normalized autocorrelation maximum
    // over 40 ms (roughly 65–800 Hz). Avoid choosing integer multiples of the period.
    private fun estimatePitch(pcm: FloatArray, center: Int) {
        // Only reuse raw filter outputs on the same decimation grid. A short final hop
        // may shift that grid, and each frame needs its own mean in sample order.
        val shiftSamples = center - previousCenter
        val sameGrid = previousCenter >= 0 && shiftSamples in 1 until filtered.size * 4 && shiftSamples % 4 == 0
        val reuse = if (sameGrid) filtered.size - shiftSamples / 4 else 0
        if (reuse > 0) filtered.copyInto(filtered, startIndex = filtered.size - reuse)
        previousCenter = center
        for (i in reuse until filtered.size) {
            val start = center - 320 + i * 4
            var sum = 0.0
            for (j in lowPass.indices) sum += lowPass[j] * pcm.getOrElse(start + j - 10) { 0f }
            filtered[i] = sum
        }
        val mean = filtered.sum() / filtered.size
        for (i in wave.indices) wave[i] = filtered[i] - mean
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

/**
 * B07: estimate resonances on a pre-emphasised 24 ms, 8 kHz frame using autocorrelation
 * LPC. Peaks of 1 / |A|² in F1 and F2 regions are compared only across voiced neighbours.
 * No phoneme or particular vowel is inferred from their absolute frequencies.
 */
private class VocalResonances {
    private val samples = DoubleArray(192)
    private val window = DoubleArray(samples.size) { .54 - .46 * cos(2 * PI * it / samples.lastIndex) }
    private val ac = DoubleArray(11)
    private val filter = DoubleArray(ac.size)
    private val saved = DoubleArray(ac.size)
    private val inverse = DoubleArray(56)
    private val cosines = Array(inverse.size) { k -> DoubleArray(ac.size) { cos(PI * k * it / 64) } }
    private var first = 0
    private var second = 0

    fun shift(pcm: FloatArray, center: Int, voicing: Float): Float {
        val f1 = first
        val f2 = second
        first = 0
        second = 0
        if (voicing < .25f) return 0f
        var last = 0.0
        for (i in samples.indices) {
            val j = center + 2 * i - samples.size
            val x = pcm.getOrElse(j) { 0f }.toDouble() + pcm.getOrElse(j + 1) { 0f }
            samples[i] = (x - .96 * last) * window[i]
            last = x
        }
        // Levinson–Durbin with diagonal loading for very narrow or constant tones.
        for (lag in ac.indices) {
            var correlation = 0.0
            for (i in lag until samples.size) correlation += samples[i] * samples[i - lag]
            ac[lag] = correlation
        }
        var error = ac[0] * 1.001 + 1e-12
        filter[0] = 1.0
        for (p in 1..ac.lastIndex) {
            var residual = ac[p]
            for (k in 1 until p) residual += filter[k] * ac[p - k]
            val reflection = (-residual / error).coerceIn(-.999, .999)
            filter.copyInto(saved, endIndex = p)
            for (k in 1 until p) filter[k] += reflection * saved[p - k]
            filter[p] = reflection
            error *= 1 - reflection * reflection
        }
        // |A|² is the cosine transform of the filter autocorrelation. Grid spacing: 62.5 Hz.
        inverse.fill(0.0)
        for (lag in filter.indices) {
            var power = 0.0
            for (i in lag until filter.size) power += filter[i] * filter[i - lag]
            if (lag != 0) power *= 2
            for (k in inverse.indices) inverse[k] += power * cosines[k][lag]
        }
        first = peak(4, 16)
        second = peak(maxOf(15, first + 4), 53)
        val low = if (first == 0 || f1 == 0) 0f else abs(f1 - first) / 6f
        val high = if (second == 0 || f2 == 0) 0f else abs(f2 - second) / 14f
        return minOf(1f, maxOf(low, high))
    }

    private fun peak(from: Int, to: Int): Int {
        var best = 0
        for (k in from..to) {
            if (inverse[k] >= inverse[k - 1] || inverse[k] > inverse[k + 1]) continue
            if (inverse[k] * 1.1 >= minOf(inverse[k - 2], inverse[k + 2])) continue
            if (best == 0 || inverse[k] < inverse[best]) best = k
        }
        return best
    }
}

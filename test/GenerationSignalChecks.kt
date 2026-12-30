package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.GenerationSignal
import dev.gaboron.spwlyrics.codec.HannFft
import dev.gaboron.spwlyrics.codec.TimingSpectrumAnalysis
import dev.gaboron.spwlyrics.domain.TimingPcm
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

internal object GenerationSignalChecks {
    fun run() {
        windowedSpectrum()
        val pcm = FloatArray(16000) { sample ->
            fun tone(hz: Int) = sin(2 * PI * sample * hz / 16000).toFloat()
            when (sample / 16) {
                in 180 until 200 -> .02f * tone(5250) // quiet unvoiced lead-in
                in 200 until 500 -> .4f * tone(220)
                in 500 until 700 -> .4f * tone(330)
                in 830 until 840 -> .4f * tone(440) // one-hop separation artefact
                else -> 0f
            }
        }
        val signal = GenerationSignal.analyze(pcm, true)
        // Multiscale context remains available even before the first short RMS window rises.
        check(signal.activity(100) < signal.activity(150) && signal.activity(150) < signal.activity(170))
        check(signal.activity(170) < signal.activity(180) && signal.activity(180) < signal.activity(300))
        check(signal.onset(180) > .5 && signal.onset(170) < .1)
        check(signal.voicing(180) < .2 && signal.voicing(300) > .8)
        check(abs(signal.pitchHz(300) - 220) < 2 && abs(signal.pitchHz(600) - 330) < 2)
        check(signal.flux(500) > signal.flux(400) + .4)
        check(signal.onset(500) > signal.onset(400) && signal.offset(500) > signal.offset(400))
        check(signal.offset(700) > .8 && signal.offset(610) < .1)
        check(signal.pause(745, 798) > .95 && signal.pause(300, 400) < .1)
        check(signal.reliability(830) < .3 && signal.onset(830) < signal.onset(200))
        check(GenerationSignal.analyze(pcm, false).onset(200) < signal.onset(200))
        check(signal.pause(200, 200) == 0.0 && signal.onset(-1) == 0.0 && signal.activity(1001) == 0.0)

        formantsAndBreath()
        dropoutsAndClipping()
        consonantContext()
        for (hz in listOf(70, 135, 450, 720)) {
            val note = FloatArray(3200) { (.2 * sin(2 * PI * hz * it / 16000)).toFloat() }
            val estimate = GenerationSignal.analyze(note, true).pitchHz(100)
            check(abs(estimate - hz) / hz < .02)
        }
        val quiet = GenerationSignal.analyze(FloatArray(321), false)
        check(quiet.pause(0, 20) == 1.0 && quiet.pitchHz(5) == 0.0 && quiet.onset(0) == 0.0)
        check(runCatching { GenerationSignal.analyze(floatArrayOf(Float.NaN), false) }.isFailure)
        var polls = 0
        val cancelled = runCatching {
            GenerationSignal.analyze(pcm, true) { if (++polls == 3) throw InterruptedException() }
        }
        check(cancelled.exceptionOrNull() is InterruptedException)
    }

    private fun windowedSpectrum() {
        val samples = FloatArray(1345) { sin(it * .17).toFloat() }
        for (size in listOf(256, 1024)) {
            val fft = HannFft(size)
            // Compare reused frames to a direct DFT, including zero padding at both edges.
            for (center in listOf(0, 672, samples.lastIndex)) {
                fft.transform(samples, center)
                for (bin in listOf(0, 1, 7, 28, size / 2, size - 1)) {
                    var real = 0.0
                    var imaginary = 0.0
                    for (i in 0 until size) {
                        val sample = samples.getOrElse(center + i - size / 2) { 0f }
                        val value = sample * (.5 - .5 * cos(2 * PI * i / (size - 1)))
                        val angle = -2 * PI * bin * i / size
                        real += value * cos(angle)
                        imaginary += value * sin(angle)
                    }
                    check(abs(fft.real[bin] - real) < 1e-9 && abs(fft.imaginary[bin] - imaginary) < 1e-9)
                }
            }
        }
        // A centered impulse has equal magnitude in every bin, including repeated low bands.
        val impulse = FloatArray(513).also { it[0] = 1f }
        val spectrum = TimingSpectrumAnalysis.analyze(TimingPcm(0, 48000, impulse))
        check(spectrum.columns == 5 && spectrum.peaks.contentEquals(floatArrayOf(1f, 0f, 0f, 0f, 0f)))
        for (band in 0 until spectrum.bands) {
            val first = band * spectrum.columns
            check(spectrum.levels[first] == 142.toByte())
            check(spectrum.levels[first + 4].toInt() == 0)
        }
    }

    private fun dropoutsAndClipping() {
        val pcm = FloatArray(16000) { i ->
            val note = (.4 * sin(2 * PI * i * 240 / 16000)).toFloat()
            when (i / 16) {
                in 150 until 160 -> 0f
                in 300 until 400 -> (note * 4).coerceIn(-1f, 1f)
                in 500 until 510 -> (.4 * sin(2 * PI * i * 5500 / 16000)).toFloat()
                in 700 until 1000 -> 0f
                else -> note
            }
        }
        val signal = GenerationSignal.analyze(pcm, true)
        check(signal.reliability(150) < .35 && signal.reliability(350) < .5)
        check(signal.reliability(500) < signal.reliability(600))
        check(signal.pause(150, 160) < .4 && signal.pause(800, 810) > .95)
        check(signal.offset(150) < signal.offset(700) && signal.onset(160) < .4)
        for (i in 0L..1000L) {
            check(signal.onset(i) in 0.0..1.0 && signal.offset(i) in 0.0..1.0)
            check(signal.voicing(i) in 0.0..1.0 && signal.reliability(i) in 0.0..1.0)
            check(signal.flux(i) in 0.0..1.0 && signal.formantShift(i) in 0.0..1.0)
            check(signal.activity(i) in 0.0..1.0 && signal.breath(i) in 0.0..1.0)
        }
    }

    private fun consonantContext() {
        val pcm = FloatArray(16000) { i ->
            when (i / 16) {
                in 100 until 120, in 300 until 320 -> (.02 * sin(2 * PI * i * 5250 / 16000)).toFloat()
                in 320 until 600 -> (.4 * sin(2 * PI * i * 200 / 16000)).toFloat()
                else -> 0f
            }
        }
        val signal = GenerationSignal.analyze(pcm, true)
        check(signal.onset(300) > signal.onset(100) + .1)
    }

    private fun formantsAndBreath() {
        val noise = Random(32)
        val pcm = FloatArray(16000) { sample ->
            fun tone(hz: Int) = sin(2 * PI * sample * hz / 16000).toFloat()
            when (sample / 16) {
                in 0 until 300 -> .25f * tone(200) + .2f * tone(400) + .2f * tone(1200)
                in 300 until 600 -> .25f * tone(200) + .2f * tone(800) + .2f * tone(2400)
                in 600 until 700 -> .03f * tone(200)
                in 700 until 800 -> .03f * tone(6200)
                in 800 until 900 -> .03f * (2 * noise.nextFloat() - 1)
                else -> 0f
            }
        }
        val signal = GenerationSignal.analyze(pcm, true)
        // Equal energy and F0, different vowel resonances.
        check(abs(signal.pitchHz(200) - signal.pitchHz(400)) < 1)
        check(signal.formantShift(300) > .4 && signal.formantShift(200) < .1)
        check(signal.offset(300) > signal.offset(200) + .2)
        check(signal.breath(850) > signal.breath(750) && signal.breath(750) > signal.breath(650))
        // Treble without periodic support is softer pause evidence than absolute silence.
        check(signal.pause(740, 760) > signal.pause(640, 660) && signal.pause(740, 760) < signal.pause(900, 950))
    }
}

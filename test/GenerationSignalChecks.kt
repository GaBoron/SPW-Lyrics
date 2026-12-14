package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.GenerationSignal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal object GenerationSignalChecks {
    fun run() {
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
        val quiet = GenerationSignal.analyze(FloatArray(321), false)
        check(quiet.pause(0, 20) == 1.0 && quiet.pitchHz(5) == 0.0 && quiet.onset(0) == 0.0)
        check(runCatching { GenerationSignal.analyze(floatArrayOf(Float.NaN), false) }.isFailure)
        var polls = 0
        val cancelled = runCatching {
            GenerationSignal.analyze(pcm, true) { if (++polls == 3) throw InterruptedException() }
        }
        check(cancelled.exceptionOrNull() is InterruptedException)
    }

    private fun formantsAndBreath() {
        val pcm = FloatArray(16000) { sample ->
            fun tone(hz: Int) = sin(2 * PI * sample * hz / 16000).toFloat()
            when (sample / 16) {
                in 0 until 300 -> .25f * tone(200) + .2f * tone(400) + .2f * tone(1200)
                in 300 until 600 -> .25f * tone(200) + .2f * tone(800) + .2f * tone(2400)
                in 600 until 700 -> .03f * tone(200)
                in 700 until 800 -> .03f * tone(6200)
                else -> 0f
            }
        }
        val signal = GenerationSignal.analyze(pcm, true)
        // Equal energy and F0, different vowel resonances.
        check(abs(signal.pitchHz(200) - signal.pitchHz(400)) < 1)
        check(signal.offset(300) > signal.offset(200) + .2)
        // Treble without periodic support is softer pause evidence than absolute silence.
        check(signal.pause(740, 760) > signal.pause(640, 660) && signal.pause(740, 760) < signal.pause(900, 950))
    }
}

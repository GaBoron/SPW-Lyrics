package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.integration.BundledFfmpeg
import dev.gaboron.spwlyrics.integration.generationengine.GenerationJob
import dev.gaboron.spwlyrics.integration.generationengine.DemucsVocals
import dev.gaboron.spwlyrics.integration.generationengine.VocalEstimate
import dev.gaboron.spwlyrics.integration.generationengine.PcmSamples
import dev.gaboron.spwlyrics.integration.generationengine.decodeVocals
import dev.gaboron.spwlyrics.integration.generationengine.logSoftmax
import dev.gaboron.spwlyrics.integration.generationengine.normalizeWaveform
import dev.gaboron.spwlyrics.integration.generationengine.resampleVocals
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

internal object GenerationAudioChecks {
    fun run() {
        bundledDecoder()
        waveformAndProbabilities()
        demucsOverlap()
    }

    private fun bundledDecoder() {
        val platform = System.getProperty("os.name")
        if (platform != "Linux" && !platform.startsWith("Windows")) return
        if (System.getProperty("os.arch") !in listOf("amd64", "x86_64")) return
        val temp = Files.createTempDirectory("lyrics-decoder")
        try {
            // 10 ms FLAC at 16 kHz; no encoder or locally installed tools required.
            val flac = Files.write(temp.resolve("短 音频.flac"), Base64.getDecoder().decode(
                "ZkxhQwAAACIEgASAAAB7AAB7A+gA8AAAAKBzTzzeDdWonA+ZvqGLta/ihAAADgYAAABmZm1wZWcA" +
                    "AAAA//hlCACfIU4AAAYfC1AOxw//DscLUAYf5jI3gTyd441oXW9LgVu+tQBc/1MgRhmiPRef6mQI" +
                    "wzRHovP9TIEYZoj0Xn+pkCMM0R6Lz/UyBGGaI9F5/qZAjDNEei8/1MgRhmiPRef6mQIwzRHovP9T" +
                    "IEYZoj0Xn+pkCC7m",
            ))
            val ffmpeg = BundledFfmpeg(temp).executable()
            val pcm = decodeVocals(flac, ffmpeg, temp, temp, false, GenerationJob()) {}
            check(pcm.size == 441 && pcm[11] > 0.12f && pcm[33] < -0.12f)
            val job = GenerationJob()
            val interrupted = runCatching { decodeVocals(flac, ffmpeg, temp, temp, false, job) { job.cancel() } }
            check(interrupted.exceptionOrNull() is CancellationException)
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    private fun waveformAndProbabilities() {
        val silence = normalizeWaveform(FloatArray(400) { 0.25f })
        check(silence.all { it == 0f })
        val centered = normalizeWaveform(floatArrayOf(1f, 2f, 3f, 4f))
        check(abs(centered.average()) < 1e-6 && abs(centered.sumOf { it.toDouble() * it } / 4 - 1) < 1e-5)
        val frame = floatArrayOf(1010f, 1011f, -2000f)
        logSoftmax(frame)
        check(abs(frame.sumOf { exp(it.toDouble()) } - 1) < 1e-6 && frame.all { it.isFinite() })
        check(abs(frame[1] - frame[0] - 1f) < 1e-6)
    }

    private fun demucsOverlap() {
        // Two HTDemucs windows with an off-grid tail. Identity prediction must reproduce
        // a low-frequency stereo downmix without phase shifts, seams or gain changes.
        val count = 400 * 1024 + 173
        val input = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
        val reference = FloatArray(count) { i ->
            val tone = (8192 * sin(i * 2 * PI * 440 / 44100)).toInt()
            input.putShort(tone.toShort()).putShort((tone * 2).toShort())
            tone * 1.5f / 32768
        }
        val job = GenerationJob()
        val samples = PcmSamples.read(input.array().inputStream(), job)
        var calls = 0
        val vocals = DemucsVocals(job).separate(samples, {}) { wave, spectrum ->
            check(wave.capacity() == 2 * 343980 && spectrum.capacity() == 4 * 2048 * 336)
            if (calls++ == 0) {
                check(abs(wave[100] * 2 - wave[343980 + 100]) < 1e-6f)
            } else {
                check(wave[343979] == 0f && wave[2 * 343980 - 1] == 0f)
            }
            // Split the signal across both branches, then require their sum at the original offset.
            for (i in 0 until wave.capacity()) wave.put(i, wave[i] * 0.25f)
            for (i in 0 until spectrum.capacity()) spectrum.put(i, spectrum[i] * 0.75f)
            VocalEstimate(wave, spectrum)
        }
        check(calls == 2 && vocals.size == count)
        // The first and last two spectral frames in the model's inverse transform are zero.
        check((2048 until count - 2048).all { abs(vocals[it] - reference[it]) < 0.0002f })
        val result = resampleVocals(vocals, job)
        val expected = resampleVocals(reference, job)
        check(result.size == (count * 160 + 440) / 441 && result.size == expected.size)
        check((800 until result.size - 800).all { abs(result[it] - expected[it]) < 1e-4f })
        check(abs(result[1700] + 0.375f) < 0.001f)
        val ultrasonic = FloatArray(44_100) { sin(it * 2 * PI * 15_000 / 44_100).toFloat() }
        val filtered = resampleVocals(ultrasonic, job)
        check((32 until filtered.size - 32).all { abs(filtered[it]) < 0.001f })
    }
}

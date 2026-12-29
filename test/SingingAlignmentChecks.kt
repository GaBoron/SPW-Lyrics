package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.HubertLexicon
import dev.gaboron.spwlyrics.application.generation.PhoneEvidence
import dev.gaboron.spwlyrics.application.generation.decodePronunciations
import dev.gaboron.spwlyrics.application.generation.recoverSungLine
import dev.gaboron.spwlyrics.application.generation.ReadingEdge
import dev.gaboron.spwlyrics.integration.generationengine.AcousticSession
import dev.gaboron.spwlyrics.integration.generationengine.GenerationJob
import dev.gaboron.spwlyrics.integration.generationengine.GenerationModel
import dev.gaboron.spwlyrics.integration.generationengine.GenerationRuntime
import dev.gaboron.spwlyrics.integration.generationengine.SingingAlignment
import dev.gaboron.spwlyrics.integration.generationengine.predictVocals
import java.nio.FloatBuffer
import java.nio.file.Path

internal object SingingAlignmentChecks {
    fun run() {
        val lexicon = HubertLexicon(
            mapOf("SP" to 0, "zh/a" to 1, "en/ay" to 2, "ja/a" to 3, "en/hh" to 4, "en/aa" to 5, "en/n" to 6),
            mapOf("zh" to mapOf("a" to "a"), "en" to mapOf("i" to "ay"), "ja" to mapOf("a" to "a")),
        )
        check(lexicon.prepare("啊 I", "zh")!!.second.map { it.single().spelling.single().code } == listOf(1, 2))
        check(lexicon.prepare("あ", null)!!.second.single().single().spelling.single().code == 3)
        check(lexicon.prepare("啊 unknown", "zh") == null)
        val compounds = HubertLexicon(mapOf("en/ay" to 1, "en/aa" to 2, "en/v" to 3),
            mapOf("en" to mapOf("moon" to "ay", "rise" to "aa", "i" to "ay")))
        val (text, pronunciations) = checkNotNull(compounds.prepare("Moonrise I've", "en"))
        check(text.joinToString("") { it.text } == "Moonrise I've")
        check(pronunciations.map { it.first().spelling.map(Char::code) } == listOf(listOf(1, 2), listOf(1, 3)))
        check(lexicon.prepare("한", null)!!.second.single().single().spelling.map { it.code } == listOf(4, 5, 6))
        val (units, graph) = checkNotNull(lexicon.prepare("啊啊", "zh"))
        val frames = Array(40) { floatArrayOf(-9f, 0f, -9f, -9f) }
        fun decode(split: Int) = decodePronunciations(
            frames, 0, lexicon.labels, units, 900, 400.0, null,
            phones = PhoneEvidence(graph, lexicon.kinds, DoubleArray(40) { if (it == split) 1.0 else 0.0 },
                LongArray(41) { 900L + it * 10 }),
        )
        for (split in listOf(14, 24)) {
            val words = decode(split).first().words
            check(words.first().endMs == 900L + split * 10 && words.last().startMs == words.first().endMs) { words }
        }
        frames.forEach {
            it[0] = 0f
            it[1] = -20f
        }
        check(decode(15).isEmpty())
        val reduced = PhoneEvidence(listOf(listOf(ReadingEdge("\u0002\u0001", 0.0)), graph.last()),
            lexicon.kinds, DoubleArray(40), LongArray(41) { 900L + it * 10 })
        fun recover() = recoverSungLine(frames, lexicon.labels, units, reduced, 950L, 950L..1250L, null, 1.0) {}
        check(recover().isEmpty())
        for (t in 6..14) frames[t] = floatArrayOf(-12f, 0f, -20f, -20f)
        for (t in 23..32) frames[t] = floatArrayOf(-12f, 0f, -20f, -20f)
        val recovered = recover().first().words
        check(recovered.joinToString("") { it.text } == "啊啊")
        check(recovered.first().startMs >= 950 && recovered.last().endMs <= 1250)
        check(recovered.first().endMs <= recovered.last().startMs)
        System.getenv("SLR_MODEL_CHECK")?.let { checkInstalled(Path.of(it)) }
    }

    // Optional local smoke test. Uses an existing verified bundle and a writable model cache.
    private fun checkInstalled(directory: Path) {
        val runtime = GenerationRuntime.current().prepareNativeDirectory(directory.resolveSibling("runtime"), GenerationJob())
        for (gpu in listOf(false, true)) {
            val job = GenerationJob(gpu) { println("Singing model device $it") }
            check(GenerationModel.HUBERT.verify(directory, job))
            SingingAlignment(directory, runtime, job, FloatArray(44100 * 13), null).use { alignment ->
                for ((index, text) in listOf("你好", "あい", "hello").withIndex()) {
                    val decode = alignment.prepare(FloatArray(16000), 3L + index * 3100, text)
                    check(decode(0, null, 1.0, null).isEmpty()) { "Matched silence: $text" }
                }
            }
            if (GenerationModel.VOCALS.installedAt(directory)) {
                check(GenerationModel.VOCALS.verify(directory, job))
                AcousticSession(directory.resolve(GenerationModel.VOCALS.nameOnDisk), runtime, job).use { model ->
                    val result = model.predictVocals(FloatBuffer.allocate(2 * 343980), FloatBuffer.allocate(4 * 2048 * 336))
                    check(result.time.remaining() == 2 * 343980 && result.frequency.remaining() == 4 * 2048 * 336)
                    check(result.time[0].isFinite() && result.frequency[0].isFinite())
                }
            }
        }
    }
}

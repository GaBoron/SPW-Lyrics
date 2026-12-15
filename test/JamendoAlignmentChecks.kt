package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.AlignmentTarget
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.integration.generationengine.GenerationJob
import dev.gaboron.spwlyrics.integration.generationengine.verifyFile
import dev.gaboron.spwlyrics.integration.generationengine.MmsSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.roundToLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Optional, local-only singing benchmark. No model/audio/download is part of the test suite. */
internal object JamendoAlignmentChecks {
    private val tracks = mapOf(
        "HILA_-_Give_Me_the_Same" to 12,
        "Avercage_-_Embers" to 12,
        "JASON_MILLER_-_CROWD_PLEASER" to 12,
        "Pure_Mids_-_The_Leader" to null, // Held out from decoder calibration; use the whole song.
    )

    fun run(directory: Path) {
        val job = GenerationJob(preferGpu = false)
        check(verifyFile(directory.resolve("vocab.json"), job,
            "0ff83fc9d044537f7c72d92db15b04917f1e50cada799957963bca61e4305971"))
        check(verifyFile(directory.resolve("model_int8.onnx"), job,
            "2eb5c3d2f6db2ef476aa7a7e1e5800145973e9064eb5292b1b9b8ada1207712a"))
        val vocab = Json.decodeFromString<Map<String, Int>>(Files.readString(directory.resolve("vocab.json")))
        val annotations = Files.readAllLines(directory.resolve("metadata.jsonl"))
            .map { Json.parseToJsonElement(it).jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }
        MmsSession(directory, job).use { model ->
            for ((song, limit) in tracks) {
                // Where a limit applies, take consecutive opening lines without filtering by quality.
                val truth = references(annotations.getValue(song), limit)
                val file = directory.resolve("$song.f32")
                val size = if (limit == null) Files.size(file) else (truth.last().last().endMs + 3_000) * 64
                check(size in 1..64_000_000L && size % 4L == 0L)
                val bytes = Files.newInputStream(file).use { it.readNBytes(size.toInt()) }
                check(bytes.size.toLong() == size)
                val pcm = FloatArray(bytes.size / 4)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(pcm)
                // Only coarse line times are visible to the solver, never word anchors.
                val targets = truth.map { row ->
                    fun coarse(ms: Long) = ((ms + 50) / 100) * 100
                    AlignmentTarget(row.joinToString("") { it.text }, coarse(row.first().startMs), coarse(row.last().endMs))
                }
                AlignmentMetricsChecks.evaluate(song, pcm, targets, truth, vocab, isolated = false) { _, samples ->
                    model.predict(samples)
                }
            }
        }
    }

    private fun references(song: JsonObject, limit: Int?): List<List<LyricWord>> {
        val lines = mutableListOf<List<LyricWord>>()
        val words = mutableListOf<LyricWord>()
        for (value in song.getValue("words").jsonArray) {
            val word = value.jsonObject
            fun time(key: String) = (word.getValue(key).jsonPrimitive.double * 1_000).roundToLong()
            val end = word.getValue("line_end").jsonPrimitive.boolean
            val text = word.getValue("text").jsonPrimitive.content + if (end) "" else " "
            words += LyricWord(time("start"), time("end"), text)
            if (end) {
                lines += words.toList()
                words.clear()
                if (lines.size == limit) break
            }
        }
        check(words.isEmpty() && lines.isNotEmpty() && (limit == null || lines.size == limit))
        return lines
    }
}

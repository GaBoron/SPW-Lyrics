package dev.gaboron.spwlyrics.integration.generationengine

import ai.onnxruntime.OnnxTensor
import dev.gaboron.spwlyrics.application.generation.AlignmentWindowDecoder
import dev.gaboron.spwlyrics.application.generation.HubertLexicon
import dev.gaboron.spwlyrics.application.generation.PhoneEvidence
import dev.gaboron.spwlyrics.application.generation.orderSupport
import dev.gaboron.spwlyrics.application.generation.recoverSungLine
import dev.gaboron.spwlyrics.application.generation.decodePronunciations
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.math.exp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Read only known entries from the verified v0.0.7 bundle. */
private const val ROOT = "1218_hfa_model_new_dict/"

private fun loadLexicon(models: Path, job: GenerationJob): HubertLexicon =
    ZipFile(models.resolve(GenerationModel.HUBERT.nameOnDisk).toFile()).use { archive ->
        fun reader(name: String) = archive.getInputStream(archive.getEntry(ROOT + name)).bufferedReader()
        val vocab = reader("vocab.json").use { Json.parseToJsonElement(it.readText()).jsonObject }
        val dictionaries = vocab.getValue("dictionaries").jsonObject.mapValues { (_, file) ->
            reader(file.jsonPrimitive.content).useLines { lines ->
                buildMap {
                    for (line in lines) {
                        if (size % 4096 == 0) job.checkActive()
                        if ('\t' in line) put(line.substringBefore('\t'), line.substringAfter('\t').trim())
                    }
                }
            }
        }
        HubertLexicon(vocab.getValue("vocab").jsonObject.mapValues { it.value.jsonPrimitive.int }, dictionaries)
    }

internal fun unpackHubert(models: Path, job: GenerationJob): Path {
    val path = models.resolve("hubert-fa-0.0.7.onnx")
    val digest = "4722c13e1d5c1d740ec69c9121f5ec37a88d534aba7637bafb480208be170183"
    if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) && verifyFile(path, job, digest)) return path
    ZipFile(models.resolve(GenerationModel.HUBERT.nameOnDisk).toFile()).use { archive ->
        val pending = Files.createTempFile(models, "hubert-", ".pending")
        try {
            archive.getInputStream(archive.getEntry(ROOT + "model.onnx")).use { input ->
                Files.newOutputStream(pending).use { output ->
                    val block = ByteArray(131072)
                    while (true) {
                        job.checkActive()
                        val count = input.read(block)
                        if (count < 0) break
                        output.write(block, 0, count)
                    }
                }
            }
            check(verifyFile(pending, job, digest)) { "HubertFA 解压校验失败。" }
            Files.move(pending, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
    }
    return path
}

internal class SingingAlignment(
    private val models: Path,
    private val runtimeDirectory: Path,
    private val job: GenerationJob,
    private val vocals: FloatArray,
    private val language: String?,
) : AutoCloseable {
    private val lexicon by lazy { loadLexicon(models, job) }
    private var hubert: AcousticSession? = null
    fun prepare(samples: FloatArray, start: Long, text: String): AlignmentWindowDecoder {
        val (units, graph) = lexicon.prepare(text, language) ?: return { _, _, _, _ -> emptyList() }
        val end = start + samples.size / 16
        if (end - start < 100) return { _, _, _, _ -> emptyList() }
        val audioEnd = vocals.size * 10L / 441
        // Adjacent lines share one context, but can consume only frames inside their legal
        // search windows. Keep a single block so retries cannot accumulate song-sized tensors.
        val block = cached?.takeIf { start >= it.start && end <= it.end } ?: run {
            val lastStart = (audioEnd - CONTEXT_MS).coerceAtLeast(0) / 10 * 10
            val first = minOf(start / 10 * 10, lastStart)
            val last = minOf(audioEnd, maxOf(first + CONTEXT_MS, end))
            infer(first, last).also { cached = it }
        }
        val left = ((start - block.start + 9) / 10).toInt()
        val right = minOf(block.frames.size, ((end - block.start) / 10).toInt())
        if (left >= right) return { _, _, _, _ -> emptyList() }
        val frames = block.frames.copyOfRange(left, right)
        val edges = block.edges.copyOfRange(left, right)
        val origin = block.start + left * 10L
        val phones = PhoneEvidence(graph, lexicon.kinds, edges, LongArray(frames.size + 1) { origin + it * 10L })
        return { expected, signal, tempo, range ->
            val matches = decodePronunciations(frames, 0, lexicon.labels, units, origin, frames.size * 10.0,
                expected, job::checkActive, signal, tempo, phones = phones)
            val support = if (matches.isEmpty() || matches.first().confidence >= 85) 1.0 else
                orderSupport(lexicon.labels, 0, job::checkActive, frames, matches.first().readings)
            val ranked = matches.map { match ->
                val outside = if (range == null) 0L else
                    (range.first - match.words.first().startMs).coerceAtLeast(0) +
                        (match.words.last().endMs - range.last).coerceAtLeast(0)
                match.copy(confidence = match.confidence * support,
                    cost = 1 - (1 - match.cost) * support + minOf(0.08, outside / 8000.0))
            }.sortedBy { it.cost }
            val best = ranked.firstOrNull()
            if (best == null || best.cost > 0.36 || range != null &&
                (best.words.first().startMs < range.first || best.words.last().endMs > range.last)) {
                val additional = recoverSungLine(frames, lexicon.labels, units, phones, expected, range,
                    signal, tempo, job::checkActive)
                (ranked + additional).sortedBy { it.cost }.distinctBy { it.words to it.readings }
            } else ranked
        }
    }

    private data class Block(
        val start: Long,
        val end: Long,
        val frames: Array<FloatArray>,
        val edges: DoubleArray,
    )

    private var cached: Block? = null

    private fun infer(start: Long, end: Long): Block {
        val from = (start * 441 / 10).toInt()
        val until = (end * 441 / 10).toInt()
        val model = hubert ?: AcousticSession(unpackHubert(models, job), runtimeDirectory, job).also { hubert = it }
        val count = until - from
        val (frames, edges) = model.predictOutputs(
            FloatBuffer.wrap(vocals, from, count).slice(), longArrayOf(1, count.toLong()),
        ) { outputs ->
            val logits = outputs.get("ph_frame_logits").get() as OnnxTensor
            val boundary = outputs.get("ph_edge_logits").get() as OnnxTensor
            val shape = logits.info.shape
            check(shape.size == 3 && shape[0] == 1L && shape[1] == 144L &&
                boundary.info.shape.contentEquals(longArrayOf(1, shape[2]))) { "HubertFA 输出尺寸不匹配。" }
            val width = shape[2].toInt()
            val data = logits.floatBuffer
            val edge = boundary.floatBuffer
            val n = minOf(width, count / 441)
            val frames = Array(n) { t ->
                FloatArray(144) { id -> data[id * width + t] }.also(::logSoftmax)
            }
            var previous = 0.0
            val edges = DoubleArray(n) { t ->
                val value = edge[t].toDouble()
                check(value.isFinite()) { "HubertFA 边界无效。" }
                val probability = 1 / (1 + exp(-value))
                val combined = minOf(1.0, probability + previous)
                previous = probability
                combined
            }
            frames to edges
        }
        return Block(start, end, frames, edges)
    }

    private companion object {
        const val CONTEXT_MS = 12_000L
    }

    override fun close() {
        hubert?.close()
    }
}

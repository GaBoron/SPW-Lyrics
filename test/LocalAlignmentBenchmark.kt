package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.generation.alignJoint
import dev.gaboron.spwlyrics.codec.TtmlCodec
import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.integration.generationengine.GenerationInput
import dev.gaboron.spwlyrics.integration.generationengine.GenerationJob
import dev.gaboron.spwlyrics.integration.generationengine.GenerationRuntime
import dev.gaboron.spwlyrics.integration.generationengine.SingingAlignment
import dev.gaboron.spwlyrics.integration.generationengine.decodeVocals
import dev.gaboron.spwlyrics.integration.generationengine.resampleVocals
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Base64

/** Run localAlignment after prepare_alignment.py. Only the scorer sees the original words. */
internal object LocalAlignmentBenchmark {
    private fun path(key: String) = Path.of(requireNotNull(System.getenv(key)) { key })
    private val ffmpeg = Path.of("src/main/resources/native/ffmpeg/windows-x64/ffmpeg.exe").toAbsolutePath()

    @JvmStatic
    fun main(args: Array<String>) {
        val first = System.getenv("SPW_FIRST")?.toInt() ?: 0
        val count = System.getenv("SPW_COUNT")?.toInt() ?: Int.MAX_VALUE
        val jitter = System.getenv("SPW_JITTER_MS")?.toInt() ?: 0
        require(jitter in 0..1000)
        val models = path("SPW_MODELS")
        val job = GenerationJob { println(it) }
        val runtime = GenerationRuntime.current().prepareNativeDirectory(models.resolveSibling("runtime"), job)
        val cases = Files.readAllLines(path("SPW_CASES")).withIndex().drop(first).take(count)
        require(cases.isNotEmpty())
        Files.newBufferedWriter(path("SPW_RESULTS"), StandardOpenOption.CREATE_NEW).use { writer ->
            val out = PrintWriter(writer)
            out.println("song\trow\testimated\tkind\tref\tpred\thint\tgap")
            for ((id, entry) in cases) {
                val (file, encoded) = entry.split('\t')
                val xml = Base64.getDecoder().decode(encoded).decodeToString()
                val rows = TtmlCodec().parse(xml, LyricsSource.LOCAL).lines
                    .filter { !it.background && !it.sourceCredit && it.words.isNotEmpty() && it.text.isNotBlank() }
                    .sortedBy { it.startMs }
                require(rows.isNotEmpty())
                val noise = kotlin.random.Random(id)
                var previous = 0L
                val lines = rows.map {
                    val start = (requireNotNull(it.startMs) + 50) / 100 * 100
                    // Preserve row order even when nearby cues jitter across each other.
                    previous = maxOf(previous, start + noise.nextInt(-jitter, jitter + 1))
                    LyricLine(previous, text = it.text, agent = it.agent)
                }
                val input = GenerationInput(LyricsDocument(LyricsSource.LOCAL, LyricsFormat.LRC, lines))
                val vocals = decodeVocals(Path.of(file), ffmpeg, models, runtime, false, job) {}
                val pcm = resampleVocals(vocals, job)
                var estimated = emptySet<Int>()
                val predictions = SingingAlignment(models, runtime, job, vocals, null).use { model ->
                    alignJoint(pcm, input.targets, false, job::checkActive, {}, prepareWindow = model::prepare,
                        onEstimated = { estimated = it.toSet() })
                }
                input.project(predictions, pcm.size / 16L)
                for ((i, line) in rows.withIndex()) {
                    val target = input.targets[i]
                    score(out, id, i, i in estimated, line.words, predictions[i], target.startMs, target.endMs)
                }
                check(!out.checkError())
                println("song=$id lines=${rows.size} estimated=${estimated.size}")
            }
        }
    }

    // Compare only shared text boundaries. Keep absent splits in the denominator for hit rates.
    private fun score(
        out: PrintWriter, id: Int, row: Int, estimated: Boolean, truth: List<LyricWord>,
        prediction: List<LyricWord>, hint: Long, end: Long,
    ) {
        fun letters(word: LyricWord) = word.text.filter(Char::isLetterOrDigit)
        val reference = truth.filter { letters(it).isNotEmpty() }
        val words = prediction.filter { letters(it).isNotEmpty() }
        check(reference.joinToString("", transform = ::letters) == words.joinToString("", transform = ::letters))
        val starts = mutableMapOf<Int, Long>()
        val ends = mutableMapOf<Int, Long>()
        var offset = 0
        for (word in words) {
            starts[offset] = word.startMs
            offset += letters(word).length
            ends[offset] = word.endMs
        }
        offset = 0
        fun record(kind: String, ref: Long, pred: Long?) {
            out.println(listOf(id, row, estimated, kind, ref, pred ?: "", hint, end - hint).joinToString("\t"))
        }
        for ((i, word) in reference.withIndex()) {
            record(if (i == 0) "first" else "start", word.startMs, starts[offset])
            offset += letters(word).length
            record(if (i == reference.lastIndex) "last" else "end", word.endMs, ends[offset])
        }
    }
}

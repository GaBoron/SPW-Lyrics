package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.application.generation.AlignmentPreview
import dev.gaboron.spwlyrics.application.generation.MmsAligner
import dev.gaboron.spwlyrics.application.generation.alignJoint
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.integration.BundledFfmpeg
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json

/** Blocking entry points for the workspace executor. Only explicit preparation can access the network. */
internal class GenerationEngine(
    cacheDirectory: Path,
    private val ffmpeg: BundledFfmpeg = BundledFfmpeg(cacheDirectory.resolveSibling("音频解码器")),
) {
    private val models = cacheDirectory.toAbsolutePath().normalize().resolve("models")
    private val active = AtomicReference<GenerationJob?>()

    private fun requiredModels(separate: Boolean) =
        GenerationModel.entries.filter { it != GenerationModel.VOCALS || separate }

    fun isReady(vocalSeparation: Boolean = false): Boolean =
        runCatching { requiredModels(vocalSeparation).all { it.installedAt(models) } }.getOrDefault(false)

    fun missing(vocalSeparation: Boolean) = requiredModels(vocalSeparation).filterNot { it.installedAt(models) }

    fun prepare(vocalSeparation: Boolean = false, mirrorFirst: Boolean = true, onProgress: (String) -> Unit) = runExclusive { job ->
        ffmpeg.executable()
        requiredModels(vocalSeparation).forEach { it.install(models, job, mirrorFirst, onProgress) }
    }

    fun align(
        audio: Path,
        document: LyricsDocument,
        language: String,
        vocalSeparation: Boolean = false,
        preferGpu: Boolean = true,
        onDevice: (String) -> Unit = {},
        onLine: (AlignmentPreview) -> Unit = {},
        onProgress: (String) -> Unit,
    ): LyricsDocument = runExclusive(GenerationJob(preferGpu, onDevice)) { job ->
        require(Files.isRegularFile(audio)) { "找不到本地音频文件。" }
        val input = GenerationInput(document)
        onProgress("正在校验本地模型…")
        for (model in requiredModels(vocalSeparation)) {
            check(model.verify(models, job)) { "${model.label}缺失或校验失败，请重新准备本地引擎。" }
        }
        val vocabulary = Json.decodeFromString<Map<String, Int>>(Files.readString(models.resolve(GenerationModel.VOCAB.nameOnDisk)))
        val pcm = decodeVocals(audio, ffmpeg.executable(), models, vocalSeparation, job, onProgress)
        job.checkActive()
        input.checkAnchors(pcm.size / 16L)
        onProgress("正在加载逐字对齐模型…")
        MmsSession(models, job).use { session ->
            val aligner = MmsAligner(job::checkActive, vocabulary, session::predict)
            val hint = language.takeUnless { it.isBlank() || it == "auto" }
            val words = alignJoint(pcm, input.targets, vocalSeparation, job::checkActive, onProgress, onLine) {
                samples, start, text, onset, signal, tempo -> aligner.candidates(samples, start, text, hint, onset, signal, tempo)
            }
            input.project(words, pcm.size / 16L)
        }
    }

    fun cancel() {
        active.get()?.cancel()
    }

    private fun <T> runExclusive(job: GenerationJob = GenerationJob(), block: (GenerationJob) -> T): T {
        check(active.compareAndSet(null, job)) { "请等待上次任务结束。" }
        try {
            job.checkActive()
            return block(job).also { job.checkActive() }
        } catch (error: Exception) {
            job.checkActive()
            throw error
        } catch (error: LinkageError) {
            throw IllegalStateException("无法加载本地推理引擎，请检查系统架构及插件安装是否完整。", error)
        } finally {
            active.compareAndSet(job, null)
        }
    }
}

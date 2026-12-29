package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.application.generation.AlignmentPreview
import dev.gaboron.spwlyrics.application.generation.alignJoint
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.integration.BundledFfmpeg
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/** Blocking entry points for the workspace executor. Only explicit preparation can access the network. */
internal class GenerationEngine(
    cacheDirectory: Path,
    private val ffmpeg: BundledFfmpeg = BundledFfmpeg(cacheDirectory.resolveSibling("音频解码器")),
) {
    private val root = cacheDirectory.toAbsolutePath().normalize()
    private val models = root.resolve("models")
    private val runtimes = root.resolve("runtime")
    private val active = AtomicReference<GenerationJob?>()

    private fun requiredModels(separate: Boolean) =
        GenerationModel.entries.filter { it != GenerationModel.VOCALS || separate }

    fun isReady(vocalSeparation: Boolean = false): Boolean =
        runCatching {
            GenerationRuntime.current().installedAt(runtimes) &&
                requiredModels(vocalSeparation).all { it.installedAt(models) }
        }.getOrDefault(false)

    fun missing(vocalSeparation: Boolean): List<GenerationAsset> {
        val runtime = GenerationRuntime.current()
        return buildList {
            if (!runtime.installedAt(runtimes)) add(runtime)
            addAll(requiredModels(vocalSeparation).filterNot { it.installedAt(models) })
        }
    }

    fun prepare(vocalSeparation: Boolean = false, mirrorFirst: Boolean = true, onProgress: (String) -> Unit) = runExclusive { job ->
        ffmpeg.executable()
        GenerationRuntime.current().install(runtimes, job, mirrorFirst, onProgress)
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
        onEstimated: (List<Int>) -> Unit = {},
        onProgress: (String) -> Unit,
    ): LyricsDocument = runExclusive(GenerationJob(preferGpu, onDevice)) { job ->
        require(Files.isRegularFile(audio)) { "找不到本地音频文件。" }
        val input = GenerationInput(document)
        onProgress("正在校验本地引擎与模型…")
        val runtimeDirectory = GenerationRuntime.current().prepareNativeDirectory(runtimes, job)
        for (model in requiredModels(vocalSeparation)) {
            check(model.verify(models, job)) { "${model.label}缺失或校验失败，请重新准备本地引擎。" }
        }
        val vocals = decodeVocals(audio, ffmpeg.executable(), models, runtimeDirectory, vocalSeparation, job, onProgress)
        val pcm = resampleVocals(vocals, job)
        job.checkActive()
        val audioMs = pcm.size / 16L
        input.checkAnchors(audioMs)
        onProgress("正在加载逐字对齐模型…")
        val hint = language.takeUnless { it.isBlank() || it == "auto" }
        SingingAlignment(models, runtimeDirectory, job, vocals, hint).use { aligner ->
            val words = alignJoint(pcm, input.targets, vocalSeparation, job::checkActive, onProgress, onLine,
                prepareWindow = aligner::prepare, language = hint,
                onEstimated = { onEstimated(input.sourceRows(it)) })
            check(words.size == input.targets.size && words.none { it.isEmpty() }) { "逐字时间轴不完整，请检查原歌词时间。" }
            input.project(words, audioMs)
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

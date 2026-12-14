package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.application.generation.processAlignment
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.integration.BundledFfmpeg
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/** Blocking entry points for the workspace executor. Only explicit preparation can access the network. */
internal class GenerationEngine(
    cacheDirectory: Path,
    ffmpeg: BundledFfmpeg = BundledFfmpeg(cacheDirectory.resolveSibling("音频解码器")),
) {
    private val runtime = GenerationRuntime(cacheDirectory.toAbsolutePath().normalize(), ffmpeg)
    private val active = AtomicReference<GenerationJob?>()

    fun isReady(vocalSeparation: Boolean = false): Boolean =
        runCatching { runtime.isReady(vocalSeparation) }.getOrDefault(false)

    fun prepare(vocalSeparation: Boolean = false, onProgress: (String) -> Unit) = runExclusive { job ->
        runtime.prepare(vocalSeparation, job, onProgress)
    }

    fun align(
        audio: Path,
        document: LyricsDocument,
        language: String,
        vocalSeparation: Boolean = false,
        onProgress: (String) -> Unit,
    ): LyricsDocument = runExclusive { job ->
        require(Files.isRegularFile(audio)) { "找不到本地音频文件。" }
        val timing = GenerationInput(document)
        val request = buildJsonObject {
            put("audioPath", audio.toAbsolutePath().toString())
            put("document", timing.payload())
            put("vocalSeparation", vocalSeparation)
            if (language.isNotBlank() && language != "auto") put("languageHint", language)
        }
        onProgress("正在加载本地引擎…")
        val builder = runtime.worker(vocalSeparation, job)
        try {
            val acoustic = job.runProcess(builder) { child ->
                child.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(request.toString()) }
                var result: JsonObject? = null
                child.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        job.checkActive()
                        val event = Json.parseToJsonElement(line).jsonObject
                        event["error"]?.let { error("本地对齐失败：${it.jsonPrimitive.content}") }
                        event["document"]?.let { result = it.jsonObject }
                        val status = when (event["stage"]?.jsonPrimitive?.content) {
                            "decoding" -> "解码音频"
                            "separating" -> "分离人声"
                            "aligning" -> "逐字对齐"
                            "postprocessing" -> "整理时间轴"
                            else -> continue
                        }
                        onProgress("$status · ${event.getValue("percent").jsonPrimitive.content}%")
                    }
                }
                checkNotNull(result) { "本地引擎未返回对齐结果，请检查运行环境和可用内存。" }
            }
            job.checkActive()
            timing.project(processAlignment(timing.constrain(acoustic)))
        } finally {
            builder.directory().deleteRecursively()
        }
    }

    fun cancel() {
        active.get()?.cancel()
    }

    private fun <T> runExclusive(block: (GenerationJob) -> T): T {
        val job = GenerationJob()
        check(active.compareAndSet(null, job)) { "请等待上次任务结束。" }
        try {
            job.checkActive()
            return block(job).also { job.checkActive() }
        } catch (error: Exception) {
            job.checkActive()
            throw error
        } finally {
            active.compareAndSet(job, null)
        }
    }
}

package dev.gaboron.spwlyrics.integration.generationui

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.gaboron.spwlyrics.application.GenerationDraft
import dev.gaboron.spwlyrics.application.GenerationSkipped
import dev.gaboron.spwlyrics.application.LyricsGeneration
import dev.gaboron.spwlyrics.application.generation.AlignmentPreview
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.domain.AutoTimingOptions
import dev.gaboron.spwlyrics.domain.EditableLyrics
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.generationengine.GenerationEngine
import dev.gaboron.spwlyrics.integration.generationengine.GenerationModel
import dev.gaboron.spwlyrics.integration.localMediaPath
import dev.gaboron.spwlyrics.storage.LyricsUiStateStore
import dev.gaboron.spwlyrics.storage.replaceGenerationFile
import dev.gaboron.spwlyrics.telemetry.AiOutcome
import dev.gaboron.spwlyrics.telemetry.Telemetry
import dev.gaboron.spwlyrics.telemetry.TelemetryAiBackend
import dev.gaboron.spwlyrics.telemetry.TelemetryFault
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal enum class GenerationPhase { IDLE, LOADING, CONFIRM, EDITING, PREPARING, GENERATING, SAVING, RESTORING }
internal enum class GenerationStatus { QUEUED, RUNNING, GENERATED, SAVED, FAILED, SKIPPED }

internal data class GenerationState(
    val tracks: List<TrackQuery> = emptyList(),
    val selected: TrackQuery? = null,
    val audioPath: Path? = null,
    val source: LyricsDocument? = null,
    val sourceName: String = "",
    val result: LyricsDocument? = null,
    val estimatedRows: List<Int> = emptyList(),
    val missing: List<GenerationModel> = emptyList(),
    val device: String = "",
    val line: AlignmentPreview? = null,
    val single: Boolean = false,
    val editorPath: String? = null,
    val phase: GenerationPhase = GenerationPhase.IDLE,
    val paused: Boolean = false,
    val progress: String = "",
    val error: String? = null,
    val canRestore: Boolean = false,
    val remaining: Int = 0,
    val completed: Int = 0,
    val statuses: Map<String, GenerationStatus> = emptyMap(),
) {
    val busy: Boolean get() = phase != GenerationPhase.IDLE
}

@Serializable
private data class GenerationQueue(val keys: List<String>, val language: String, val separate: Boolean, val gpu: Boolean = true)

/** Owned by the plugin, not a composition. All commands and all published state run on the EDT. */
internal class GenerationController(
    root: Path,
    private val preferences: LyricsUiStateStore,
    private val currentTrack: () -> TrackQuery?,
    private val engine: GenerationEngine,
    private val afterSaved: (TrackQuery, Boolean?, String?) -> Unit,
    cachedDocument: (TrackQuery) -> LyricsDocument? = { null },
) : AutoCloseable {
    var state by mutableStateOf(GenerationState())
        private set
    var options by mutableStateOf(preferences.autoTiming())
        private set
    val background = BackgroundTiming()

    private var afterDownload: (() -> Unit)? = null

    fun configure(value: AutoTimingOptions) {
        if (!editable) return
        if (preferences.rememberAutoTiming(value)) options = value
        else idle(error = "无法保存打轴设置，请检查插件数据目录。")
    }

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "spw-lyrics-generation").apply { isDaemon = true }
    }
    private val directory = root.resolve("自动生成歌词")
    private val generation = LyricsGeneration(directory, cachedDocument)
    private val jobs = directory.resolve("队列.json")
    private val checkpoint = directory.resolve("队列进度")
    private val reasons = mutableMapOf<String, String>()
    private var failures = 0
    private var skipped = 0
    private var draft: GenerationDraft? = null
    private var queue: GenerationQueue? = null
    private var byKey = emptyMap<String, TrackQuery>()
    @Volatile private var closed = false
    @Volatile private var epoch = 0L
    private val editable get() = !closed && !state.busy && !state.paused

    var initialized = false
        private set

    fun load(library: List<TrackQuery>) {
        if (!editable) return
        initialized = true
        val selected = state.selected
        run(GenerationPhase.LOADING) { id ->
            val playing = runCatching(currentTrack).getOrNull()?.takeIf(::local)
            val tracks = (library + listOfNotNull(playing)).filter(::local).distinctBy { it.path }
            val indexed = tracks.associateBy { it.key }
            val keys = generation.draftKeys()
            val statuses = indexed.keys.filter { it in keys }.associateWith { GenerationStatus.GENERATED }
            val pending = if (Files.notExists(jobs)) null else Json.decodeFromString<GenerationQueue>(Files.readString(jobs))
            val completed = if (pending == null || Files.notExists(checkpoint)) 0
                else Files.readString(checkpoint).toIntOrNull()?.coerceIn(0, pending.keys.size) ?: 0
            val saved = pending?.copy(keys = pending.keys.drop(completed).filter(indexed::containsKey))
                ?.takeIf { it.keys.isNotEmpty() }
            val chosen = saved?.keys?.firstOrNull()?.let(indexed::get) ?: indexed[selected?.key]
                ?: statuses.keys.firstOrNull()?.let(indexed::get)
            post(id) {
                byKey = indexed
                draft = null
                queue = saved
                state = GenerationState(tracks = tracks,
                    statuses = statuses + saved?.keys.orEmpty().associateWith { GenerationStatus.QUEUED },
                    remaining = saved?.keys?.size ?: 0, paused = saved != null, selected = chosen,
                    progress = when {
                        saved != null -> "有未完成的任务，继续后从当前歌曲重新生成。"
                        tracks.isEmpty() -> "没有可用的本地歌曲。"
                        else -> ""
                    })
                if (chosen != null && saved == null && chosen.key in statuses) select(chosen)
            }
        }
    }

    fun viewResults() {
        if (editable && state.single) state = state.copy(single = false, line = null, device = "", error = null, progress = "")
    }

    fun select(track: TrackQuery) {
        if (!editable || track !in state.tracks) return
        draft = null
        state = state.copy(single = false, device = "", line = null, selected = track,
            audioPath = null, source = null, sourceName = "", result = null, canRestore = false)
        run(GenerationPhase.LOADING) { id ->
            val audio = audio(track)
            val backup = generation.canRestore(audio)
            val read = runCatching { generation.open(track, audio) }
            post(id) {
                show(track, audio, read.getOrNull(), backup)
                val problem = read.exceptionOrNull()?.message ?: reasons[track.key]
                idle(error = problem)
            }
        }
    }

    /** Check before queue creation. Dismissing the prompt cannot start a download or a job. */
    private fun whenReady(separate: Boolean, single: Boolean, action: (() -> Unit)? = null) {
        state = state.copy(single = single, line = null, device = "", error = null, progress = "")
        val missing = runCatching { engine.missing(separate) }.getOrElse {
            idle(error = describe(it))
            return
        }
        if (missing.isEmpty()) {
            if (action != null) action() else prepare()
        } else {
            afterDownload = action
            state = state.copy(phase = GenerationPhase.CONFIRM, missing = missing)
        }
    }

    fun requestRepair() {
        if (!editable) return
        state = state.copy(editorPath = null)
        whenReady(options.separate, single = true)
    }

    fun prepare() {
        if (closed || state.phase != GenerationPhase.CONFIRM && !editable) return
        background.dismiss()
        val continuation = afterDownload
        afterDownload = null
        val separate = if (state.paused) queue?.separate ?: options.separate else options.separate
        val mirror = options.mirrorFirst
        run(GenerationPhase.PREPARING) { id ->
            engine.prepare(separate, mirror) { progress(id, it) }
            post(id) {
                if (continuation == null) idle("本地模型已就绪。")
                else continuation()
            }
        }
    }

    fun alignEditor(
        track: TrackQuery,
        source: LyricsDocument?,
        origin: DraftSource? = null,
        apply: (EditableLyrics) -> Boolean,
    ) {
        if (!editable) return
        val settings = options
        background.dismiss()
        background.attach(apply)
        state = state.copy(single = true, editorPath = track.path, line = null, device = "")
        run(GenerationPhase.EDITING) { id ->
            val path = audio(track)
            val input = generation.editorInput(track, path, source)
            post(id) {
                whenReady(settings.separate, single = true) { generateEditor(path, input, settings, origin) }
            }
        }
    }

    private fun generateEditor(
        path: Path,
        input: GenerationDraft,
        settings: AutoTimingOptions,
        origin: DraftSource?,
    ) {
        Telemetry.aiStart(single = true, separateVocals = settings.separate)
        run(GenerationPhase.EDITING) { id ->
            var estimates = emptyList<Int>()
            var audioMs = 0L
            var inferMs = 0L
            var backend = TelemetryAiBackend.UNKNOWN
            val generated = generation.generate(path, input) {
                align(id, path, it, settings.language, settings.separate, settings.gpu,
                    onEstimated = { rows -> estimates = rows },
                    onTiming = { aud, inf, be -> audioMs = aud; inferMs = inf; backend = be })
            }
            val lyrics = checkNotNull(generated.result)
            val result = TtmlEditCodec.openRaw(checkNotNull(lyrics.rawTtml))
            val unresolved = lyrics.lines.count { !it.sourceCredit && !it.background && it.text.isNotBlank() && it.words.isEmpty() }
            post(id) {
                val delivered = background.deliver(path, result, origin)
                Telemetry.aiFinish(AiOutcome.OK, background = !delivered, audioMs = audioMs, inferMs = inferMs, backend = backend)
                if (delivered) idle(timingSummary(estimates, unresolved))
                else idle("已保留独立草稿，可在后台打轴面板打开。" + timingSummary(estimates, unresolved))
            }
        }
    }

    fun applied(draft: BackgroundDraft) {
        background.opened(draft)
        if (state.single && !state.busy && state.editorPath == draft.audio.toString()) {
            idle("已应用逐字草稿，请试听校对。")
        }
    }

    private fun align(
        id: Long, audio: Path, document: LyricsDocument, language: String, separate: Boolean,
        gpu: Boolean, onEstimated: (List<Int>) -> Unit,
        onTiming: (Long, Long, TelemetryAiBackend) -> Unit = { _, _, _ -> },
    ) =
        engine.align(audio, document, language, separate, gpu,
            onEstimated = onEstimated,
            onTiming = onTiming,
            onDevice = { device -> post(id) { state = state.copy(device = device) } },
            onLine = { line -> post(id) { state = state.copy(line = line) } },
            onProgress = { progress(id, it) })

    fun generate(tracks: List<TrackQuery>) {
        if (!editable) return
        state = state.copy(single = false)
        val local = tracks.filter(::local).distinctBy { it.path }
        if (local.isEmpty()) return idle(error = "请选择本地歌曲。")
        val settings = options
        whenReady(settings.separate, single = false) {
            val previous = state.tracks
            run(GenerationPhase.LOADING) { id ->
                val indexed = local.associateBy { it.key }
                val tracksWithResults = (local + previous).distinctBy { it.path }
                val pending = GenerationQueue(indexed.keys.toList(), settings.language, settings.separate, settings.gpu)
                post(id) {
                    byKey = indexed
                    state = state.copy(tracks = tracksWithResults)
                    start(pending)
                }
            }
        }
    }

    private fun start(pending: GenerationQueue) {
        background.dismiss()
        val keys = pending.keys
        PluginLog.info("自动打轴开始 数量=${keys.size} 分离人声=${pending.separate} GPU=${pending.gpu}")
        queue = pending
        failures = 0
        skipped = 0
        keys.forEach { reasons.remove(it) }
        state = state.copy(statuses = state.statuses + keys.associateWith { GenerationStatus.QUEUED },
            completed = 0, remaining = keys.size)
        next(pending, start = true)
    }

    private fun next(pending: GenerationQueue, start: Boolean = false) {
        val key = pending.keys.first()
        val track = byKey.getValue(key)
        draft = null
        state = state.copy(selected = track, audioPath = null, source = null, sourceName = "", result = null, canRestore = false,
            paused = false, line = null, device = "", statuses = state.statuses + (key to GenerationStatus.RUNNING))
        val done = state.completed
        run(GenerationPhase.GENERATING) { id ->
            // A cursor avoids rewriting the entire library for every track in a large batch.
            if (start) {
                Files.deleteIfExists(checkpoint)
                replaceGenerationFile(jobs, Json.encodeToString(pending).toByteArray())
            }
            Telemetry.aiStart(single = false, separateVocals = pending.separate)
            var audioMs = 0L
            var inferMs = 0L
            var backend = TelemetryAiBackend.UNKNOWN
            val attempt = runCatching {
                val audio = audio(track)
                val restore = generation.canRestore(audio)
                var estimates = emptyList<Int>()
                val generated = generation.generate(track, audio) { document ->
                    check(active(id))
                    align(id, audio, document, pending.language, pending.separate, pending.gpu,
                        onEstimated = { estimates = it },
                        onTiming = { aud, inf, be -> audioMs = aud; inferMs = inf; backend = be })
                }
                generated.copy(estimatedRows = estimates) to restore
            }
            // Linearize acceptance on the EDT. A stopped worker never schedules a draft or queue update.
            post(id) {
                val failure = attempt.exceptionOrNull()
                if (failure != null) {
                    if (failure is GenerationSkipped) {
                        skipped++
                        Telemetry.aiFinish(AiOutcome.SKIP, background = true)
                    } else {
                        failures++
                        Telemetry.aiFinish(AiOutcome.FAIL, background = true)
                        reportGenerationFault(failure)
                    }
                    reasons[key] = describe(failure)
                    val status = if (failure is GenerationSkipped) GenerationStatus.SKIPPED else GenerationStatus.FAILED
                    state = state.copy(statuses = state.statuses + (key to status))
                } else {
                    Telemetry.aiFinish(AiOutcome.OK, background = true, audioMs = audioMs, inferMs = inferMs, backend = backend)
                    val (generated, restore) = attempt.getOrThrow()
                    show(track, Path.of(generated.revision.audio), generated, restore)
                    state = state.copy(statuses = state.statuses + (key to GenerationStatus.GENERATED))
                }
                val remaining = pending.keys.subList(1, pending.keys.size)
                val successor = pending.copy(keys = remaining).takeIf { remaining.isNotEmpty() }
                queue = successor
                state = state.copy(completed = state.completed + 1, remaining = remaining.size)
                val accepted = attempt.getOrNull()?.first
                // Persist before starting another worker. No file/tag write occurs without a separate save().
                worker.execute {
                    val disk = runCatching {
                        if (accepted != null) generation.remember(track, accepted)
                        if (successor == null) clearJobs()
                        else replaceGenerationFile(checkpoint, (done + 1).toString().toByteArray())
                    }
                    post(id) {
                        val error = disk.exceptionOrNull()
                        if (error != null) idle(error = "保存生成记录失败：${describe(error)}")
                        else if (successor != null) next(successor)
                        else {
                            val produced = state.completed - failures - skipped
                            idle("生成 $produced 首 · 跳过 $skipped 首 · 失败 $failures 首。详情见「打轴结果」。")
                        }
                    }
                }
            }
        }
    }

    fun pause() {
        if (closed || state.phase != GenerationPhase.GENERATING) return
        val pending = queue ?: return
        epoch++
        engine.cancel()
        state = state.copy(phase = GenerationPhase.IDLE, paused = true,
            statuses = state.statuses + (pending.keys.first() to GenerationStatus.QUEUED),
            progress = "已暂停，继续后从当前歌曲重新生成。")
    }

    fun resume() {
        if (!closed && state.paused) queue?.let { pending ->
            if (!state.busy) whenReady(pending.separate, single = false) {
                next(pending, start = state.completed == 0)
            }
        }
    }

    private fun clearJobs() {
        Files.deleteIfExists(jobs)
        Files.deleteIfExists(checkpoint)
    }

    fun cancel() {
        if (state.phase == GenerationPhase.CONFIRM || state.phase == GenerationPhase.PREPARING) {
            afterDownload = null
            epoch++
            engine.cancel()
            idle("已取消准备。")
            return
        }
        if (closed || !(state.paused || state.phase in listOf(GenerationPhase.GENERATING, GenerationPhase.EDITING))) return
        if (state.phase in listOf(GenerationPhase.GENERATING, GenerationPhase.EDITING)) {
            Telemetry.aiFinish(AiOutcome.CANCEL, background = !state.single)
        }
        epoch++
        engine.cancel()
        if (queue != null) {
            queue = null
            val id = epoch
            worker.execute {
                runCatching { clearJobs() }.onFailure { error -> post(id) { idle(error = describe(error)) } }
            }
        }
        state = state.copy(line = null, paused = false, remaining = 0, statuses = state.statuses.filterValues {
            it != GenerationStatus.QUEUED && it != GenerationStatus.RUNNING
        })
        idle("已取消。")
    }

    fun save(format: MetadataLyricsFormat = MetadataLyricsFormat.TTML, embedded: Boolean = false) {
        if (!editable) return
        val track = state.selected ?: return
        val input = draft?.takeIf { it.result != null } ?: return
        run(GenerationPhase.SAVING) { id ->
            val audio = audio(track)
            val saved = generation.save(track, audio, input, format, embedded)
            Telemetry.saveLyrics(format, ok = true)
            val backup = generation.canRestore(audio)
            val refresh = runCatching { afterSaved(track, embedded, if (embedded) null else LyricsGeneration.extension(format)) }
            post(id) {
                show(track, audio, saved, backup)
                state = state.copy(statuses = state.statuses + (track.key to GenerationStatus.SAVED))
                idle(if (refresh.isSuccess) "已写入 ${format.label}。" else "已写入，未能刷新播放页，请重新加载歌曲。")
            }
        }
    }

    fun restore() {
        if (!editable || !state.canRestore) return
        val track = state.selected ?: return
        run(GenerationPhase.RESTORING) { id ->
            generation.restore(track, audio(track))
            runCatching { afterSaved(track, null, null) }
            post(id) {
                state = state.copy(statuses = state.statuses - track.key)
                reasons.remove(track.key)
                idle()
                select(track)
            }
        }
    }

    private fun show(track: TrackQuery, audio: Path, value: GenerationDraft?, restore: Boolean) {
        draft = value
        val status = state.statuses[track.key]
        val statuses = if (value?.result == null && status in listOf(GenerationStatus.GENERATED, GenerationStatus.SAVED))
            state.statuses - track.key else state.statuses
        state = state.copy(selected = track, audioPath = audio, source = value?.source, sourceName = value?.sourceName.orEmpty(),
            result = value?.result, estimatedRows = value?.estimatedRows.orEmpty(), canRestore = restore, statuses = statuses)
    }

    private fun run(phase: GenerationPhase, task: (Long) -> Unit) {
        val id = ++epoch
        PluginLog.detail { "自动打轴 阶段=$phase" }
        state = state.copy(phase = phase, progress = "", error = null)
        worker.execute {
            if (active(id)) runCatching { task(id) }.onFailure { failure ->
                if (phase == GenerationPhase.EDITING) {
                    Telemetry.aiFinish(AiOutcome.FAIL)
                    reportGenerationFault(failure)
                } else if (phase == GenerationPhase.PREPARING) {
                    reportGenerationFault(failure)
                }
                post(id) { idle(error = describe(failure)) }
            }
        }
    }

    private fun reportGenerationFault(error: Throwable) {
        val msg = error.message.orEmpty()
        val fault = when {
            "下载失败" in msg -> TelemetryFault.model_download_fail
            "校验失败" in msg -> TelemetryFault.model_verify_fail
            "解码音频" in msg || "音频过长" in msg -> TelemetryFault.audio_decode_fail
            else -> TelemetryFault.ai_infer_fail
        }
        Telemetry.fault(fault)
    }

    private fun idle(progress: String = "", error: String? = null) {
        if (state.phase in listOf(GenerationPhase.EDITING, GenerationPhase.PREPARING,
                GenerationPhase.GENERATING, GenerationPhase.CONFIRM)) {
            background.finish(progress, error, batch = !state.single)
            if (state.single) background.detach()
        }
        state = state.copy(phase = GenerationPhase.IDLE, progress = progress, error = error)
    }

    private fun active(id: Long) = !closed && epoch == id
    private fun progress(id: Long, message: String) = post(id) { state = state.copy(progress = message) }
    private fun post(id: Long, command: () -> Unit) = EventQueue.invokeLater { if (active(id)) command() }
    private fun describe(error: Throwable): String {
        if (error !is GenerationSkipped) PluginLog.taskFailure("自动打轴失败 阶段=${state.phase}", error)
        return error.message?.takeIf(String::isNotBlank) ?: "操作失败，请重试。"
    }
    private fun local(track: TrackQuery) = !track.isExternalPlayback && localMediaPath(track.path) != null
    private fun audio(track: TrackQuery) = requireNotNull(localMediaPath(track.path)) { "请选择本地歌曲。" }.toRealPath()

    override fun close() {
        if (closed) return
        afterDownload = null
        background.detach()
        closed = true
        engine.cancel()
        worker.shutdown()
    }
}

internal fun timingSummary(estimated: List<Int>, retained: Int): String = buildString {
    append("已生成逐字时间。")
    if (estimated.isNotEmpty()) {
        append("其中 ${estimated.size} 行为估算，请重点校对第 ")
        append(estimated.take(8).joinToString("、"))
        append(if (estimated.size > 8) " 等行。" else " 行。")
    }
    if (retained > 0) append("另有 $retained 行保留原时间标记。")
}

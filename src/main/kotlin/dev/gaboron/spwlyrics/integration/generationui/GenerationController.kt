package dev.gaboron.spwlyrics.integration.generationui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.gaboron.spwlyrics.application.GenerationDraft
import dev.gaboron.spwlyrics.application.GenerationSkipped
import dev.gaboron.spwlyrics.application.LyricsGeneration
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.generationengine.GenerationEngine
import dev.gaboron.spwlyrics.integration.localMediaPath
import dev.gaboron.spwlyrics.storage.replaceGenerationFile
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal enum class GenerationPhase { IDLE, LOADING, PREPARING, GENERATING, SAVING, RESTORING }
internal enum class GenerationStatus { QUEUED, RUNNING, GENERATED, SAVED, FAILED, SKIPPED }

internal data class GenerationState(
    val tracks: List<TrackQuery> = emptyList(),
    val selected: TrackQuery? = null,
    val audioPath: Path? = null,
    val source: LyricsDocument? = null,
    val sourceName: String = "",
    val result: LyricsDocument? = null,
    val ready: Boolean = false,
    val separationReady: Boolean = false,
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
private data class GenerationQueue(val keys: List<String>, val language: String, val separate: Boolean)

/** Owned by the plugin, not a composition. All commands and all published state run on the EDT. */
internal class GenerationController(
    root: Path,
    private val currentTrack: () -> TrackQuery?,
    private val library: () -> List<TrackQuery>,
    private val engine: GenerationEngine,
    private val afterSaved: (TrackQuery, Boolean?, String?) -> Unit,
    cachedDocument: (TrackQuery) -> LyricsDocument? = { null },
) : AutoCloseable {
    var state by mutableStateOf(GenerationState())
        private set
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "spw-lyrics-generation").apply { isDaemon = true }
    }
    private val directory = root.resolve("自动生成歌词")
    private val generation = LyricsGeneration(directory, cachedDocument)
    private val jobs = directory.resolve("队列.json")
    private val checkpoint = directory.resolve("队列进度")
    private val reasons = mutableMapOf<String, String>()
    private var draft: GenerationDraft? = null
    private var queue: GenerationQueue? = null
    private var byKey = emptyMap<String, TrackQuery>()
    @Volatile private var closed = false
    @Volatile private var epoch = 0L
    private val editable get() = !closed && !state.busy && !state.paused

    fun load() {
        if (!editable) return
        val selected = state.selected
        run(GenerationPhase.LOADING) { id ->
            val playing = runCatching(currentTrack).getOrNull()?.takeIf(::local)
            val songs = runCatching(library)
            val tracks = (listOfNotNull(playing) + songs.getOrDefault(emptyList())).filter(::local).distinctBy { it.path }
            if (tracks.isEmpty()) songs.getOrThrow()
            val indexed = tracks.associateBy { it.key }
            val keys = generation.draftKeys()
            val statuses = indexed.keys.filter { it in keys }.associateWith { GenerationStatus.GENERATED }
            val pending = if (Files.notExists(jobs)) null else Json.decodeFromString<GenerationQueue>(Files.readString(jobs))
            val completed = if (pending == null || Files.notExists(checkpoint)) 0
                else Files.readString(checkpoint).toIntOrNull()?.coerceIn(0, pending.keys.size) ?: 0
            val saved = pending?.copy(keys = pending.keys.drop(completed).filter(indexed::containsKey))
                ?.takeIf { it.keys.isNotEmpty() }
            val chosen = saved?.keys?.firstOrNull()?.let(indexed::get) ?: indexed[selected?.key] ?: tracks.firstOrNull()
            val ready = engine.isReady()
            val separate = engine.isReady(true)
            post(id) {
                byKey = indexed
                draft = null
                queue = saved
                state = GenerationState(tracks = tracks, ready = ready, separationReady = separate,
                    statuses = statuses + saved?.keys.orEmpty().associateWith { GenerationStatus.QUEUED },
                    remaining = saved?.keys?.size ?: 0, paused = saved != null, selected = chosen,
                    progress = when {
                        saved != null -> "有未完成的任务，继续后从当前歌曲重新生成。"
                        tracks.isEmpty() -> "没有可用的本地歌曲。"
                        else -> ""
                    })
                if (chosen != null && saved == null) select(chosen)
            }
        }
    }

    fun current() {
        if (!editable) return
        run(GenerationPhase.LOADING) { id ->
            val track = currentTrack()?.takeIf(::local) ?: error("没有正在播放的本地歌曲。")
            post(id) {
                val selected = state.tracks.firstOrNull { it.path == track.path } ?: track
                if (selected !in state.tracks) {
                    byKey = byKey + (track.key to track)
                    state = state.copy(tracks = listOf(track) + state.tracks)
                }
                idle()
                select(selected)
            }
        }
    }

    fun select(track: TrackQuery) {
        if (!editable || track !in state.tracks) return
        draft = null
        state = state.copy(selected = track, audioPath = null, source = null, sourceName = "", result = null, canRestore = false)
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

    fun prepare(vocalSeparation: Boolean = false) {
        if (!editable) return
        run(GenerationPhase.PREPARING) { id ->
            engine.prepare(vocalSeparation) { progress(id, it) }
            val ready = engine.isReady()
            val separation = engine.isReady(true)
            post(id) {
                state = state.copy(ready = ready, separationReady = separation)
                idle("本地引擎已就绪。")
            }
        }
    }

    fun generate(tracks: List<TrackQuery>, language: String, vocalSeparation: Boolean = false) {
        if (!editable || language !in setOf("auto", "zh", "ja", "en", "ko")) return
        val keys = tracks.map { it.key }.distinct().filter(byKey::containsKey)
        if (keys.isEmpty()) return
        val pending = GenerationQueue(keys, language, vocalSeparation)
        queue = pending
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
            paused = false, statuses = state.statuses + (key to GenerationStatus.RUNNING))
        val done = state.completed
        run(GenerationPhase.GENERATING) { id ->
            // A cursor avoids rewriting the entire library for every track in a large batch.
            if (start) {
                Files.deleteIfExists(checkpoint)
                replaceGenerationFile(jobs, Json.encodeToString(pending).toByteArray())
            }
            val attempt = runCatching {
                val audio = audio(track)
                val restore = generation.canRestore(audio)
                val generated = generation.generate(track, audio) { document ->
                    check(active(id))
                    engine.align(audio, document, pending.language, pending.separate) { progress(id, it) }
                }
                generated to restore
            }
            // Linearize acceptance on the EDT. A stopped worker never schedules a draft or queue update.
            post(id) {
                val failure = attempt.exceptionOrNull()
                if (failure != null) {
                    reasons[key] = describe(failure)
                    val status = if (failure is GenerationSkipped) GenerationStatus.SKIPPED else GenerationStatus.FAILED
                    state = state.copy(statuses = state.statuses + (key to status))
                } else {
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
                        else idle("已处理 ${state.completed} 首，生成结果保存在本地草稿中。", reasons[key])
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
            next(pending, start = state.completed == 0)
        }
    }

    private fun clearJobs() {
        Files.deleteIfExists(jobs)
        Files.deleteIfExists(checkpoint)
    }

    fun cancel() {
        if (closed || !(state.paused || state.phase in listOf(GenerationPhase.GENERATING, GenerationPhase.PREPARING))) return
        epoch++
        engine.cancel()
        if (queue != null) {
            queue = null
            val id = epoch
            worker.execute {
                runCatching { clearJobs() }.onFailure { error -> post(id) { idle(error = describe(error)) } }
            }
        }
        state = state.copy(paused = false, remaining = 0, statuses = state.statuses.filterValues {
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
            result = value?.result, canRestore = restore, statuses = statuses)
    }

    private fun run(phase: GenerationPhase, task: (Long) -> Unit) {
        val id = ++epoch
        state = state.copy(phase = phase, progress = "", error = null)
        worker.execute {
            if (active(id)) runCatching { task(id) }.onFailure { failure ->
                post(id) { idle(error = describe(failure)) }
            }
        }
    }

    private fun idle(progress: String = "", error: String? = null) {
        state = state.copy(phase = GenerationPhase.IDLE, progress = progress, error = error)
    }

    private fun active(id: Long) = !closed && epoch == id
    private fun progress(id: Long, message: String) = post(id) { state = state.copy(progress = message) }
    private fun post(id: Long, command: () -> Unit) = EventQueue.invokeLater { if (active(id)) command() }
    private fun describe(error: Throwable) = error.message?.takeIf(String::isNotBlank) ?: "操作失败，请重试。"
    private fun local(track: TrackQuery) = !track.isExternalPlayback && localMediaPath(track.path) != null
    private fun audio(track: TrackQuery) = requireNotNull(localMediaPath(track.path)) { "请选择本地歌曲。" }.toRealPath()

    override fun close() {
        if (closed) return
        closed = true
        engine.cancel()
        worker.shutdown()
    }
}

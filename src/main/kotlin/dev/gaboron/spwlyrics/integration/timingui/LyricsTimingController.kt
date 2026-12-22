package dev.gaboron.spwlyrics.integration.timingui

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import androidx.compose.runtime.*
import dev.gaboron.spwlyrics.application.*
import dev.gaboron.spwlyrics.codec.LyricEditTime
import dev.gaboron.spwlyrics.codec.TtmlEditCodec
import dev.gaboron.spwlyrics.integration.generationui.GenerationController
import dev.gaboron.spwlyrics.integration.generationui.DraftSource
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorState
import dev.gaboron.spwlyrics.codec.TimingTextChange
import dev.gaboron.spwlyrics.codec.TimingTextFormatting
import dev.gaboron.spwlyrics.codec.TimingWordPreparation
import dev.gaboron.spwlyrics.codec.TimingWordAlignment
import dev.gaboron.spwlyrics.domain.*
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorController
import dev.gaboron.spwlyrics.integration.metadataui.TimingDraft
import dev.gaboron.spwlyrics.integration.JavaSoundCalibrationAudio
import dev.gaboron.spwlyrics.storage.TimingCalibrationStore
import dev.gaboron.spwlyrics.storage.MemoryTimingCalibrationStore
import dev.gaboron.spwlyrics.telemetry.Telemetry
import dev.gaboron.spwlyrics.telemetry.TelemetryFeature
import kotlin.math.roundToLong
import java.lang.reflect.InvocationTargetException
import java.util.ArrayDeque

/** Coordinates the pure timing rules, draft edits and host transport; it owns no audio player. */
internal class LyricsTimingController(private val editor: MetadataEditorController, private val transport: TimingPlayback,
    calibrationStore: TimingCalibrationStore = MemoryTimingCalibrationStore(),
    decoder: TimingAudioDecoder? = null, createBeatAudio: () -> CalibrationBeatAudio = ::JavaSoundCalibrationAudio,
    initialControls: TimingControls = TimingControls(),
    private val saveControls: (TimingControls) -> Boolean = { true },
    val generation: GenerationController? = null,
    private val searchLyrics: (TrackQuery, (LyricsDocument) -> Unit) -> Unit = { _, _ -> },
) : AutoCloseable {
    val calibration = TimingCalibrationController(calibrationStore, createBeatAudio)
    val spectrum = TimingSpectrumController(decoder ?: object : TimingAudioDecoder {
        override fun decode(path: java.nio.file.Path, startMs: Long, durationMs: Long, cancelled: () -> Boolean): TimingPcm =
            error("当前工作区无法分析音频。")
        override fun cancel() {}
    })
    val audioPath get() = editor.state.loaded?.path
    var state by mutableStateOf(TimingEditorState()); private set
    var playback by mutableStateOf<TimingPlaybackSnapshot?>(null); private set
    var controls by mutableStateOf(initialControls); private set
    var selectionRevision by mutableIntStateOf(0); private set
    private var loaded: Any? = null
    private var base: EditableLyrics? = null
    private var observedEdits: Any? = null
    private var retryAfter = 0L
    private var originalRate: Float? = null
    private var changedRate = false
    private data class Press(val snapshot: TimingPlaybackSnapshot, val cursor: TimingCursor?, val at: Long)
    private val pressing = mutableMapOf<TimingMark, Press>()
    private data class Edit(val previous: TimingProgress, val next: TimingProgress, val apply: (redoing: Boolean) -> Boolean)
    private val undo = ArrayDeque<Edit>()
    private val redo = ArrayDeque<Edit>()

    fun poll() {
        syncDraft()
        val path = editor.state.loaded?.path ?: return
        if (System.nanoTime() < retryAfter) return
        try {
            playback = transport.read(path)
            if (originalRate == null) originalRate = playback?.rate
            state = state.copy(available = true, error = if (!state.available) false else state.error,
                message = if (!state.available) "已连接宿主，可以开始打轴。" else state.message)
        } catch (error: Exception) {
            playback = null
            pressing.clear()
            retryAfter = System.nanoTime() + 1_000_000_000
            fail(error)
            state = state.copy(available = false)
        }
    }

    private fun syncDraft() {
        val current = editor.state
        val base = current.structured
        if (loaded !== current.loaded) spectrum.reset()
        if (loaded !== current.loaded || this.base !== base || observedEdits !== current.lineEdits) {
            loaded = current.loaded
            undo.clear(); redo.clear(); pressing.clear()
            adoptDraft()
            val cursors = LyricTiming.cursors(state.lines)
            val cursor = cursors.firstOrNull { it.lineId == current.selectedLineId } ?: cursors.firstOrNull()
            state = state.copy(progress = TimingProgress(cursor), skipped = emptySet(), emptyBeats = emptyMap())
        }
        state = state.copy(busy = current.busy,
            preparing = current.structured == null && current.validating || current.loaded == null,
            canUndo = undo.isNotEmpty(), canRedo = redo.isNotEmpty())
    }

    private fun adoptDraft() {
        val current = editor.state
        base = current.structured
        observedEdits = current.lineEdits
        state = state.copy(lines = base?.lines.orEmpty().map { current.lineEdits[it.id] ?: it })
    }

    fun choose(cursor: TimingCursor) {
        syncDraft()
        if (state.busy || cursor !in LyricTiming.cursors(state.lines)) return
        pressing.clear()
        state = state.copy(progress = TimingProgress(cursor), skipped = state.skipped - cursor.lineId, error = false)
        editor.selectLine(cursor.lineId)
        selectionRevision++
    }

    fun move(delta: Int, seek: Boolean = false) = perform {
        syncDraft()
        val order = LyricTiming.cursors(state.lines, state.skipped)
        if (order.isEmpty()) return@perform
        val index = order.indexOf(state.cursor).takeIf { it >= 0 } ?: 0
        val target = order[(index + delta).coerceIn(0, order.lastIndex)]
        choose(target)
        if (seek) seekToCursor()
    }

    fun moveLine(delta: Int) {
        val rows = state.lines.filter { it.id !in state.skipped && it.words.any { word -> word.text.isNotBlank() } }
        if (rows.isEmpty()) return
        val index = rows.indexOfFirst { it.id == state.cursor?.lineId }.coerceAtLeast(0)
        val line = rows[(index + delta).coerceIn(0, rows.lastIndex)]
        choose(TimingCursor(line.id, line.words.indexOfFirst { it.text.isNotBlank() }))
    }

    fun boundary(last: Boolean) = perform {
        val words = LyricTiming.cursors(state.lines, state.skipped).filter { it.lineId == state.cursor?.lineId }
        (if (last) words.lastOrNull() else words.firstOrNull())?.let { choose(it); seekToCursor() }
    }

    fun press(mark: TimingMark) = perform {
        syncDraft()
        if (!state.canRecord || pressing.containsKey(mark) || state.judge != TimingJudge.DOWN && pressing.isNotEmpty()) return@perform
        val sample = read()
        pressing[mark] = Press(sample, state.cursor, System.nanoTime())
        if (state.judge == TimingJudge.DOWN) record(mark, sample.positionMs, sample.rate)
    }

    fun release(mark: TimingMark) = perform {
        val start = pressing.remove(mark) ?: return@perform
        if (state.judge == TimingJudge.DOWN || start.cursor != state.cursor) return@perform
        val end = read()
        val elapsedMs = (System.nanoTime() - start.at) / 1_000_000
        check(start.snapshot.trackId == end.trackId && start.snapshot.seekGeneration == end.seekGeneration && end.positionMs >= start.snapshot.positionMs &&
            end.positionMs - start.snapshot.positionMs <= elapsedMs * 2 + 500) { "按键期间发生切歌或跳转，本次按键未写入，请重试。" }
        val time = if (state.judge == TimingJudge.UP) end.positionMs else start.snapshot.positionMs + (end.positionMs - start.snapshot.positionMs) / 2
        record(mark, time, end.rate)
    }

    fun click(mark: TimingMark) {
        if (!pressing.containsKey(mark)) press(mark)
        release(mark)
    }
    fun cancelPress(mark: TimingMark? = null) { if (mark == null) pressing.clear() else pressing.remove(mark) }

    private fun record(mark: TimingMark, sampledTime: Long, rate: Float) {
        Telemetry.use(TelemetryFeature.TIMING_MANUAL)
        val time = (sampledTime - (calibration.saved?.delayMs ?: 0) * rate.toDouble()).roundToLong().coerceAtLeast(0)
        val beforeProgress = state.progress
        val change = LyricTiming.mark(state.lines, beforeProgress, mark, time, state.options, state.skipped,
            state.emptyBeats[state.cursor] ?: 0)
        val before = change.lines.keys.associateWith { id -> state.lines.first { it.id == id } }
        check(apply(change.lines)) { "歌词草稿已变化，请重新选择后打轴。" }
        rememberEdit(Edit(beforeProgress, change.progress) { redoing -> apply(if (redoing) change.lines else before) })
        state = state.copy(progress = change.progress, message = if (change.progress.cursor == null) "已到最后一个词；核对后写入歌曲文件。"
            else if (change.lines.isEmpty()) "空拍 ${change.progress.emptyBeat} / ${state.emptyBeats[state.cursor] ?: 0}"
            else "已记录 ${LyricEditTime.format((time + state.options.offsetMs).coerceAtLeast(0))}。", error = false)
        change.progress.cursor?.let { editor.selectLine(it.lineId) }
        selectionRevision++
        syncDraft()
    }

    private fun apply(lines: Map<Int, EditableLyricLine>): Boolean {
        val expected = base?.raw ?: return false
        if (lines.isNotEmpty() && !editor.applyTimingLines(expected, lines)) return false
        observedEdits = editor.state.lineEdits
        if (lines.isNotEmpty()) state = state.copy(lines = state.lines.map { lines[it.id] ?: it })
        return true
    }

    fun undo(redoing: Boolean = false) = perform {
        syncDraft()
        if (state.busy) return@perform
        val source = if (redoing) redo else undo
        val target = if (redoing) undo else redo
        val edit = source.peekLast() ?: return@perform
        check(edit.apply(redoing)) { "草稿已变化，无法恢复这一步。" }
        source.removeLast(); target.addLast(edit); pressing.clear()
        state = state.copy(progress = if (redoing) edit.next else edit.previous, message = if (redoing) "已重做上一步打轴。" else "已撤销上一步打轴。", error = false)
        state.cursor?.let { editor.selectLine(it.lineId) }
        selectionRevision++
        syncDraft()
    }

    val canStartTiming get() = editor.state.let {
        it.loaded != null && !it.busy && !it.validating && it.onlineImport == null &&
            it.pendingWrite == null && it.pendingDiscard == null
    }

    fun autoTime() {
        if (!canStartTiming) return
        val track = editor.editingTrack() ?: return
        val before = editor.state
        if (before.previewError != null) {
            fail(IllegalArgumentException("请先修正歌词格式或手动搜索歌词。"))
            return
        }
        pressing.clear()
        val loaded = before.loaded ?: return
        val source = DraftSource(loaded.path, loaded.revision, before.draft.lyrics)
        generation?.alignEditor(track, before.preview, source) { lyrics ->
            source.matches(editor.state) && replaceLyrics(editor.state, lyrics)
        }
    }

    // Retry once the editor is ready, including when the user reopened the same document.
    fun applyPendingDraft() {
        val controller = generation ?: return
        if (!canStartTiming || controller.state.busy) return
        val current = editor.state
        val pending = controller.background.drafts.lastOrNull { it.source?.matches(current) == true } ?: return
        if (replaceLyrics(current, pending.lyrics)) controller.applied(pending)
    }

    fun searchTimingLyrics() {
        if (!canStartTiming) return
        val track = editor.editingTrack() ?: return
        val before = editor.state
        searchLyrics(track) { document ->
            perform {
                check(replaceLyrics(before, TtmlEditCodec.open(document))) { "草稿已变化，请重新搜索。" }
            }
        }
    }

    private fun replaceLyrics(before: MetadataEditorState, lyrics: EditableLyrics): Boolean {
        val current = editor.state
        if (!canStartTiming || current.loaded !== before.loaded || current.draft.lyrics != before.draft.lyrics ||
            current.structured !== before.structured || current.lineEdits !== before.lineEdits) return false
        syncDraft()
        val previous = state.progress
        val old = before.structured?.let { TimingDraft(it, before.lineEdits, before.draft.lyrics) }
        val after = TimingDraft(lyrics, emptyMap(), lyrics.raw)
        if (!restoreDraft(after)) return false
        val next = TimingProgress(LyricTiming.cursors(state.lines).firstOrNull())
        if (old != null) rememberEdit(Edit(previous, next) { redo -> restoreDraft(if (redo) after else old) })
        pressing.clear()
        state = state.copy(progress = next, skipped = emptySet(), emptyBeats = emptyMap(), error = false)
        next.cursor?.let { editor.selectLine(it.lineId) }
        selectionRevision++
        syncDraft()
        return true
    }

    fun prepare(mode: TimingSplit) = changeText { TimingWordPreparation.prepare(it, mode) }

    fun format(format: TimingTextFormat) = changeText { TimingTextFormatting.format(it, format) }

    fun preparePronunciationAt(line: EditableLyricLine, offset: Int) {
        syncDraft()
        if (state.lines.none { it.id == line.id && it.text == line.text && it.words.isEmpty() }) return
        changeText(anchor = line.id to offset) { TimingWordPreparation.prepare(it, TimingSplit.PRONUNCIATION, onlyUntimed = true) }
    }

    private fun changeText(anchor: Pair<Int, Int>? = null, transform: (EditableLyrics) -> TimingTextChange) = perform {
        syncDraft()
        if (state.busy || state.preparing) return@perform
        pressing.clear()
        val previous = state.progress
        editor.transformTimingText(transform) { before, after ->
            adoptDraft()
            val cursors = LyricTiming.cursors(state.lines, state.skipped)
            val requested = anchor?.let { (id, offset) ->
                val line = state.lines.firstOrNull { it.id == id }
                val word = line?.let(TimingWordAlignment::from)?.ranges?.indexOfFirst { it != null && offset in it }
                word?.takeIf { it >= 0 }?.let { TimingCursor(id, it) }
            }
            val next = when {
                requested != null -> TimingProgress(requested)
                previous.cursor in cursors -> previous
                else -> TimingProgress(cursors.firstOrNull { it.lineId == editor.state.selectedLineId } ?: cursors.firstOrNull())
            }
            rememberEdit(Edit(previous, next) { redoing -> restoreDraft(if (redoing) after else before) })
            state = state.copy(progress = next, skipped = if (requested != null) state.skipped - requested.lineId else state.skipped,
                error = false)
            if (requested != null) editor.selectLine(requested.lineId)
            selectionRevision++
            syncDraft()
        }
    }

    private fun restoreDraft(draft: TimingDraft): Boolean {
        if (!editor.restoreTimingDraft(draft)) return false
        adoptDraft()
        return true
    }

    private fun rememberEdit(edit: Edit) {
        undo.addLast(edit)
        while (undo.size > 100) undo.removeFirst()
        redo.clear()
    }
    fun editRange(cursor: TimingCursor, start: Long, end: Long) = perform {
        syncDraft()
        check(!state.busy && !state.preparing) { "请等待歌词读取完成。" }
        val before = state.lines.first { it.id == cursor.lineId }
        val maximum = playback?.durationMs?.takeIf { it > 0 } ?: Long.MAX_VALUE
        val after = TimingRangeEdit.change(state.lines, cursor, start, end.coerceAtMost(maximum))
        if (before == after) return@perform
        val previous = state.progress
        check(apply(mapOf(before.id to after))) { "歌词草稿已变化，请重新拖动。" }
        val next = TimingProgress(cursor)
        rememberEdit(Edit(previous, next) { redoing -> apply(mapOf(before.id to if (redoing) after else before)) })
        pressing.clear()
        state = state.copy(progress = next, error = false, message = "已调整区间，可用 ${controls.shortcut(TimingCommand.UNDO).label} 撤销。")
        editor.selectLine(cursor.lineId)
        selectionRevision++
        syncDraft()
    }
    fun judge(value: TimingJudge) { pressing.clear(); state = state.copy(judge = value) }
    fun options(value: TimingOptions) {
        require(value.offsetMs in -2000..2000)
        pressing.clear(); state = state.copy(options = value)
    }
    fun emptyBeats(value: Int) {
        val cursor = state.cursor ?: return
        state = state.copy(emptyBeats = state.emptyBeats + (cursor to value.coerceIn(0, 16)), progress = state.progress.copy(emptyBeat = 0))
    }
    fun skipLine() {
        val id = state.cursor?.lineId ?: return
        val skipped = state.skipped + id
        val remaining = LyricTiming.cursors(state.lines, skipped)
        val currentIndex = state.lines.indexOfFirst { it.id == id }
        val nextIds = state.lines.drop(currentIndex + 1).map { it.id }.toSet()
        val next = remaining.firstOrNull { it.lineId in nextIds } ?: remaining.firstOrNull()
        pressing.clear(); state = state.copy(skipped = skipped, progress = TimingProgress(next), message = "已跳过本句；点击本句中的词可恢复参与打轴。")
        selectionRevision++
    }

    fun playPause() = perform { val sample = read(); val path = editor.state.loaded!!.path; if (sample.playing) transport.pause(path) else transport.play(path); cancelPress() }
    fun seekStep(forward: Boolean) = perform {
        val sample = read()
        seekTo(controls.seekTarget(sample.positionMs, sample.durationMs, forward))
    }

    fun changeControls(value: TimingControls) {
        if (controls == value) return
        check(saveControls(value)) { "无法保存打轴设置，请检查插件数据目录。" }
        cancelPress()
        controls = value
    }
    fun seekToCursor() = perform {
        val cursor = state.cursor ?: return@perform
        val word = state.lines.first { it.id == cursor.lineId }.words[cursor.word]
        transport.seek(editor.state.loaded!!.path, LyricEditTime.parse(word.start) ?: 0); cancelPress()
    }
    fun seekTo(positionMs: Long) = perform { transport.seek(editor.state.loaded?.path ?: error("请先读取歌曲。"), positionMs.coerceAtLeast(0)); cancelPress() }
    fun startCalibration() = perform {
        transport.pauseForCalibration()
        cancelPress(); calibration.start(state.judge)
    }
    fun rate(value: Float) = perform {
        val sample = read()
        if (originalRate == null) originalRate = sample.rate
        transport.rate(editor.state.loaded!!.path, value.coerceIn(.5f, 2f))
        changedRate = true
        cancelPress()
    }

    fun leave() {
        cancelPress()
        val restore = originalRate
        if (changedRate && restore != null) {
            try {
                transport.restoreRate(restore)
                changedRate = false
            } catch (error: Exception) {
                fail(error)
                PluginLog.hostWarning("恢复打轴前倍速失败", error)
                return
            }
        }
        originalRate = null
    }
    fun stepRate(delta: Float) = perform { rate((read().rate + delta).coerceIn(.5f, 2f)) }
    private fun read(): TimingPlaybackSnapshot = transport.read(editor.state.loaded?.path ?: error("请先读取歌曲文件。")).also { playback = it }
    private fun perform(action: () -> Unit) { try { action() } catch (error: Exception) { pressing.clear(); fail(error) } }
    private fun fail(error: Exception) {
        val cause = if (error is InvocationTargetException) error.targetException else error
        if (!state.error) PluginLog.taskFailure("打轴播放操作失败", cause)
        state = state.copy(error = true, message = cause.message ?: "宿主操作未完成，请检查当前播放歌曲。")
    }
    override fun close() { leave(); spectrum.close(); calibration.close() }
}

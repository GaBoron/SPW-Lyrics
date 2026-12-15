package dev.gaboron.spwlyrics.integration.workspace

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import dev.gaboron.spwlyrics.application.LyricsBatchProcessor
import dev.gaboron.spwlyrics.codec.MetadataLyricsExport
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.integration.localMediaPath
import java.nio.file.Path
import dev.gaboron.spwlyrics.integration.batchui.BatchProcessingController
import dev.gaboron.spwlyrics.integration.generationui.GenerationController
import dev.gaboron.spwlyrics.integration.manualui.ManualSearchController
import dev.gaboron.spwlyrics.integration.manualui.ManualSearchOperations
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorController
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorOperations
import dev.gaboron.spwlyrics.integration.metadataui.MetadataLyricsView
import dev.gaboron.spwlyrics.integration.metadataui.MetadataTutorialStep
import dev.gaboron.spwlyrics.integration.manualui.ManualTutorialStep
import dev.gaboron.spwlyrics.integration.batchui.BatchTutorialStep
import dev.gaboron.spwlyrics.integration.tutorialui.*
import dev.gaboron.spwlyrics.storage.FileAudioMetadataStore
import dev.gaboron.spwlyrics.storage.LyricsUiStateStore
import dev.gaboron.spwlyrics.application.TimingPlayback
import dev.gaboron.spwlyrics.application.TimingAudioDecoder
import dev.gaboron.spwlyrics.storage.TimingCalibrationStore
import dev.gaboron.spwlyrics.integration.timingui.LyricsTimingController

internal enum class LyricsToolPage(val title: String) {
    SEARCH("手动搜索"), METADATA("元数据编辑"), BATCH("批量管理")
}

/** All controllers outlive individual tabs and compositions. All access is on the EDT. */
internal class LyricsWorkspaceSession(
    manualOperations: ManualSearchOperations,
    metadataOperations: MetadataEditorOperations,
    private val tutorialPreferences: TutorialPreferences,
    processor: LyricsBatchProcessor,
    describeFailure: (Throwable) -> String,
    timingPlayback: TimingPlayback,
    calibrationStore: TimingCalibrationStore,
    timingAudio: TimingAudioDecoder,
    uiState: LyricsUiStateStore,
    // Generation outlives this page so closing the workspace never drops a running queue.
    val generation: GenerationController,
) : AutoCloseable {
    val manual = ManualSearchController(manualOperations)
    val metadata = MetadataEditorController(FileAudioMetadataStore(), metadataOperations)
    val batch = BatchProcessingController(processor, describeFailure)
    val metadataTutorial = tutorial(TutorialKind.METADATA, MetadataTutorialStep.entries) {
        if (metadata.state.loaded == null && !metadata.state.busy) metadata.current()
    }
    val manualTutorial = tutorial(TutorialKind.SEARCH, ManualTutorialStep.entries) {
        manual.followCurrentTrack()
    }
    val batchTutorial = tutorial(TutorialKind.BATCH, BatchTutorialStep.entries) {
        if (batch.state.keys.isEmpty()) batch.load()
    }
    val batchMetadata = MetadataEditorController(FileAudioMetadataStore(), metadataOperations, lyricsWritingEnabled = false)
    val timing = LyricsTimingController(metadata, timingPlayback, calibrationStore, timingAudio,
        initialControls = uiState.timingControls(), saveControls = uiState::rememberTimingControls,
        generation = generation, searchLyrics = { query, apply ->
            if (!manual.state.mutating) {
                select(LyricsToolPage.SEARCH, initialize = false)
                manual.searchMetadata(query) { document ->
                    select(LyricsToolPage.METADATA, initialize = false)
                    selectLyricsView(MetadataLyricsView.TIMING)
                    apply(document)
                }
            }
        })
    var page by mutableStateOf(LyricsToolPage.SEARCH)
        private set
    var lyricsView by mutableStateOf(MetadataLyricsView.STRUCTURED)
        private set
    val timingFocused get() = page == LyricsToolPage.METADATA && lyricsView == MetadataLyricsView.TIMING

    private val initialized = mutableSetOf<LyricsToolPage>()

    fun select(value: LyricsToolPage, initialize: Boolean = true) {
        if (timingFocused && value != LyricsToolPage.METADATA) timing.leave()
        page = value
        if (!initialize) return
        if (value == LyricsToolPage.SEARCH) {
            if (!manualTutorial.active || manual.state.metadataOnly) manual.followCurrentTrack()
            return
        }
        if (!initialized.add(value)) return
        when (value) {
            LyricsToolPage.SEARCH -> Unit
            LyricsToolPage.BATCH -> {
                if (!batchTutorial.active) batch.load()
            }
            LyricsToolPage.METADATA -> if (!metadataTutorial.active && metadata.state.loaded == null && !metadata.state.busy) metadata.current()
        }
    }

    private fun <S : TutorialStep> tutorial(kind: TutorialKind, steps: List<S>, finished: () -> Unit) =
        TutorialController(steps, { tutorialPreferences.completed(kind) }, { tutorialPreferences.saveCompleted(kind, it) },
            onFinished = finished, claimSponsorship = { tutorialPreferences.claimSponsorTutorial(kind) })

    fun resetTutorials() {
        manualTutorial.reset()
        metadataTutorial.reset()
        batchTutorial.reset()
    }

    fun selectLyricsView(value: MetadataLyricsView) {
        if (timingFocused && value != MetadataLyricsView.TIMING) timing.leave()
        lyricsView = value
    }

    fun editGeneratedLyrics() {
        val state = generation.state
        val track = state.selected ?: return
        val audio = state.audioPath ?: localMediaPath(track.path) ?: return
        val ttml = state.result?.rawTtml
        if (ttml != null) openTimingDraft(audio, ttml)
        else if (!manual.state.mutating) {
            select(LyricsToolPage.SEARCH, initialize = false)
            manual.searchMetadata(track) { document ->
                openTimingDraft(audio, MetadataLyricsExport.encode(document, MetadataLyricsFormat.TTML))
            }
        }
    }

    fun openTimingDraft(audio: Path, ttml: String, onImported: () -> Unit = {}) {
        metadata.importGenerated(audio, ttml, opening = {
            select(LyricsToolPage.METADATA, initialize = false)
            selectLyricsView(MetadataLyricsView.STRUCTURED)
        }, ready = {
            if (page == LyricsToolPage.METADATA) selectLyricsView(MetadataLyricsView.TIMING)
            onImported()
        })
    }

    fun requestClose(close: () -> Unit) {
        if (metadata.state.pendingDiscard != null || batchMetadata.state.pendingDiscard != null) return
        metadata.requestDiscard { batchMetadata.requestDiscard(close) }
    }
    override fun close() {
        generation.background.detach()
        timing.close()
        manual.close()
        metadata.close()
        batchMetadata.close()
        batch.close()
    }
}

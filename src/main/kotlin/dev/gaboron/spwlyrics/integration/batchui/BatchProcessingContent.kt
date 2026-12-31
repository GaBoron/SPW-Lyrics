package dev.gaboron.spwlyrics.integration.batchui

import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.ItemDivider
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import dev.gaboron.spwlyrics.application.LyricsBatchItemState
import dev.gaboron.spwlyrics.application.LyricsBatchState
import dev.gaboron.spwlyrics.integration.composeui.*
import dev.gaboron.spwlyrics.integration.generationui.GenerationController
import dev.gaboron.spwlyrics.integration.generationui.GenerationFeedback
import dev.gaboron.spwlyrics.integration.generationui.GenerationResults
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorController
import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget
import dev.gaboron.spwlyrics.integration.workspace.*
import java.nio.file.Path

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun BatchProcessingContent(
    controller: BatchProcessingActions,
    editor: MetadataEditorController,
    tutorial: BatchTutorialStep? = null,
    generation: GenerationController? = null,
    canEdit: Boolean = false,
    editGenerated: () -> Unit = {},
) {
    val state = controller.state
    var subPage by remember { mutableStateOf(BatchSubPage.MAIN) }
    var listKeyword by remember { mutableStateOf("") }
    var listFilterTab by remember { mutableStateOf(BatchTrackFilterTab.ALL) }
    var resultsTab by remember { mutableStateOf(BatchTrackFilterTab.SUCCEEDED) }
    var resultsKeyword by remember { mutableStateOf("") }
    val timing = generation?.state
    LaunchedEffect(generation, timing?.busy, state.busy, state.keys.isEmpty()) {
        if (generation != null && !state.busy && state.keys.isNotEmpty() && !generation.initialized &&
            !generation.state.busy && !generation.state.paused
        ) {
            generation.load(state.snapshot.items.map { it.query })
        }
    }
    var editing by remember { mutableStateOf(false) }
    var writeOptions by remember { mutableStateOf(false) }
    var afterClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    val shownEditing = tutorial?.let { it == BatchTutorialStep.EDIT } ?: editing
    val pane = updateTransition(shownEditing, label = "batch editor")
    val paneDuration = motionMillis(220)
    val paneWidth by pane.animateDp(transitionSpec = { tween(paneDuration) }, label = "editor and gap") {
        if (it) 376.dp else 0.dp
    }
    LaunchedEffect(pane.currentState, pane.targetState, pane.isRunning, afterClose) {
        if (!pane.currentState && !pane.targetState && !pane.isRunning) {
            afterClose?.let { action ->
                afterClose = null
                editor.clear()
                action()
            }
        }
    }
    val running = timing?.busy == true || timing?.paused == true
    val editable = state.editable && !editor.state.busy && !running && afterClose == null
    val closeEditor: (() -> Unit) -> Unit = { action ->
        editor.requestDiscard { editing = false; afterClose = action }
    }
    val summary = remember(state.snapshot, state.selectedKeys) { BatchProgressSummary.from(state) }
    val counts = remember(state.snapshot) { BatchFilterCounts.from(state.snapshot.items) }
    val failedTotal = counts.failed
    val hasResults = remember(state.snapshot) { hasBatchTaskResults(state.snapshot) }
    val openResults: (BatchTrackFilterTab?) -> Unit = { tab ->
        closeEditor {
            resultsTab = tab ?: defaultBatchResultsTab(counts)
            subPage = BatchSubPage.RESULTS
        }
    }
    val showGenerationFeedback = generation != null && !state.active && !generation.state.single &&
        (running || generation.state.progress.isNotEmpty() || generation.state.error != null)
    val showBatchProgress = !showGenerationFeedback && (
        state.active ||
            state.snapshot.state == LyricsBatchState.COMPLETED ||
            state.snapshot.state == LyricsBatchState.CANCELLED ||
            failedTotal > 0
        )
    val progressKind = when {
        showGenerationFeedback -> BatchProgressKind.GENERATION
        showBatchProgress -> BatchProgressKind.BATCH
        else -> BatchProgressKind.NONE
    }
    val showStatusLine = state.error ||
        (state.snapshot.items.isEmpty() && !state.busy) ||
        (state.snapshot.writingMetadata && (state.active || state.snapshot.state == LyricsBatchState.COMPLETED))
    val effectiveSubPage = when {
        tutorial != null -> BatchSubPage.MAIN
        subPage == BatchSubPage.GENERATION && generation == null -> BatchSubPage.MAIN
        else -> subPage
    }

    LyricsPageTransition(
        value = effectiveSubPage,
        order = { it.ordinal },
        modifier = Modifier.fillMaxSize(),
    ) { page ->
        when (page) {
            BatchSubPage.GENERATION -> if (generation != null) {
                GenerationResults(generation, canEdit, editGenerated) { subPage = BatchSubPage.MAIN }
            }
            BatchSubPage.RESULTS -> BatchResultsPage(
                state = state,
                counts = counts,
                selectedTab = resultsTab,
                onSelectTab = { resultsTab = it },
                keyword = resultsKeyword,
                onKeywordChange = { resultsKeyword = it },
                editable = editable,
                retryEnabled = editable && failedTotal > 0,
                onRetry = { closeEditor { controller.retry() } },
                onEdit = { query ->
                    if (afterClose == null && !running) {
                        editing = true
                        editor.openPath(Path.of(query.path))
                    }
                },
                onBack = { closeEditor { subPage = BatchSubPage.MAIN } },
                shownEditing = shownEditing,
                paneWidth = paneWidth,
                editorContent = { modifier ->
                    BatchTrackEditor(editor, { closeEditor {} }, modifier)
                },
            )
            BatchSubPage.MAIN -> Column(
                Modifier.fillMaxSize().onPreviewKeyEvent {
                    if (it.type == KeyEventType.KeyDown && it.key == Key.F5) {
                        controller.refresh()
                        true
                    } else false
                },
            ) {
        // Slim top toolbar: library summary and non-batch navigation utilities only.
        Row(
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val librarySummary = when {
                state.snapshot.items.isEmpty() && state.busy -> "正在读取音乐库…"
                state.snapshot.items.isEmpty() -> "曲库暂无歌曲"
                else -> "SPW 曲库共 ${state.snapshot.items.size} 首"
            }
            LyricsTransition(librarySummary, Modifier.weight(1f)) { summaryText ->
                Text(
                    summaryText,
                    color = SaltTheme.colors.subText,
                    style = SaltTheme.textStyles.sub,
                    maxLines = 1,
                )
            }
            if (failedTotal > 0) {
                DesktopButton(
                    "失败汇总 ($failedTotal)",
                    { openResults(BatchTrackFilterTab.FAILED) },
                    enabled = !state.busy && !editor.state.busy && afterClose == null,
                )
            }
            if (hasResults) {
                DesktopButton(
                    if (state.snapshot.writingMetadata) "写入结果" else "处理结果",
                    { openResults(null) },
                    enabled = !state.busy && !editor.state.busy && afterClose == null,
                )
            }
            if (generation != null) {
                DesktopButton(
                    "打轴结果",
                    {
                        closeEditor {
                            generation.viewResults()
                            subPage = BatchSubPage.GENERATION
                        }
                    },
                    enabled = state.editable && !editor.state.busy && afterClose == null && !(generation.state.single && running),
                )
            }
            DesktopButton(
                "刷新音乐库",
                controller::refresh,
                Modifier.tutorialTarget(BatchTutorialTarget.REFRESH),
                enabled = editable,
                glyph = DesktopGlyph.Refresh,
            )
        }

        // Main track list (+ slide-in per-track metadata editor on wide screens).
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth >= 900.dp
            val list: @Composable (Modifier) -> Unit = { modifier ->
                BatchTrackList(
                    state = state,
                    selectedCount = summary.selected,
                    counts = counts,
                    keyword = if (tutorial != null) "" else listKeyword,
                    onKeywordChange = { listKeyword = it },
                    filterTab = if (tutorial != null) BatchTrackFilterTab.ALL else listFilterTab,
                    onFilterTabChange = { listFilterTab = it },
                    select = controller::select,
                    selectAll = controller::selectAll,
                    selectKeys = controller::selectKeys,
                    edit = { query ->
                        if (afterClose == null && !running) {
                            editing = true
                            editor.openPath(Path.of(query.path))
                        }
                    },
                    modifier = modifier,
                )
            }
            val fields: @Composable (Modifier) -> Unit = { modifier ->
                BatchTrackEditor(editor, { closeEditor {} }, modifier.tutorialTarget(BatchTutorialTarget.EDIT))
            }
            if (tutorial == BatchTutorialStep.OPTIONS) LyricsSection(Modifier.fillMaxSize()) {
                LyricsScroll(Modifier.fillMaxSize().padding(16.dp)) {
                    BatchMetadataOptionsContent(state.selectedKeys.size, {}, {})
                }
            } else if (wide) Row(Modifier.fillMaxSize()) {
                list(Modifier.weight(1f).fillMaxHeight())
                BatchEditorPane(paneWidth) { fields(Modifier.fillMaxSize()) }
            } else LyricsPageTransition(shownEditing, { if (it) 1 else 0 }, Modifier.fillMaxSize()) { detail ->
                if (detail) fields(Modifier.fillMaxSize()) else list(Modifier.fillMaxSize())
            }
        }

        // Keep the top gap inside each transition so collapsed states leave zero dead vertical space.
        LyricsLayoutTransition(progressKind, Modifier.fillMaxWidth()) { kind ->
            when (kind) {
                BatchProgressKind.GENERATION -> if (generation != null) {
                    Box(Modifier.padding(top = 12.dp)) {
                        LyricsSection(Modifier.fillMaxWidth()) {
                            Column(
                                Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                GenerationFeedback(generation)
                                if (running) {
                                    LyricsStatus("批量打轴只生成本地草稿，完成后请在「打轴结果」中校对并确认写入。")
                                }
                            }
                        }
                    }
                }
                BatchProgressKind.BATCH -> Box(Modifier.padding(top = 12.dp)) {
                    BatchProgressPanel(
                        state = state,
                        summary = summary,
                        failedTotal = failedTotal,
                        retryEnabled = editable && failedTotal > 0,
                        pauseOrResume = controller::pauseOrResume,
                        stop = controller::stop,
                        retry = { closeEditor { controller.retry() } },
                        onViewResults = { openResults(null) },
                        onViewFailed = { openResults(BatchTrackFilterTab.FAILED) },
                        modifier = Modifier.fillMaxWidth().tutorialTarget(BatchTutorialTarget.PROGRESS),
                    )
                }
                BatchProgressKind.NONE -> Unit
            }
        }

        LyricsLayoutTransition(if (showStatusLine) state.message to state.error else null, Modifier.fillMaxWidth()) { status ->
            if (status != null) {
                Box(Modifier.padding(top = 12.dp)) {
                    LyricsStatus(status.first, status.second)
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Anchored bottom action bar mirroring the manual search page.
        BatchBottomActionBar(
            selectedCount = summary.selected,
            includeCached = state.includeCached,
            includeCachedEnabled = state.editable,
            actionsEnabled = editable && state.selectedKeys.isNotEmpty(),
            primary = !state.active,
            loading = state.busy,
            hasGeneration = generation != null,
            toggleIncludeCached = { controller.includeCached(!state.includeCached) },
            onGenerate = {
                if (generation != null) {
                    val tracks = state.snapshot.items
                        .filterIndexed { i, _ -> state.keys[i] in state.selectedKeys }
                        .map { it.query }
                    closeEditor { generation.generate(tracks) }
                }
            },
            onWrite = { closeEditor { writeOptions = true } },
            onCache = { closeEditor { controller.start() } },
        )
            }
        }
    }

    if (writeOptions) BatchMetadataDialog(state.selectedKeys.size, { writeOptions = false }) {
        writeOptions = false
        controller.start(it)
    }
}

private enum class BatchSubPage { MAIN, RESULTS, GENERATION }
private enum class BatchProgressKind { NONE, BATCH, GENERATION }

@Composable
private fun BatchBottomActionBar(
    selectedCount: Int,
    includeCached: Boolean,
    includeCachedEnabled: Boolean,
    actionsEnabled: Boolean,
    primary: Boolean,
    loading: Boolean,
    hasGeneration: Boolean,
    toggleIncludeCached: () -> Unit,
    onGenerate: () -> Unit,
    onWrite: () -> Unit,
    onCache: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ItemDivider(startIndent = 0.dp)
        BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            val wide = maxWidth >= 680.dp
            val scopeControls: @Composable () -> Unit = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "已选 $selectedCount 首",
                        style = SaltTheme.textStyles.sub,
                        color = if (selectedCount > 0) SaltTheme.colors.text else SaltTheme.colors.subText,
                    )
                    Box(Modifier.width(1.dp).height(14.dp).background(SaltTheme.colors.stroke))
                    Box(Modifier.tutorialTarget(BatchTutorialTarget.REPROCESS)) {
                        DesktopTooltip("仅影响「缓存歌词」，不影响批量写入和批量打轴。") {
                            DesktopCheck(
                                includeCached,
                                toggleIncludeCached,
                                includeCachedEnabled,
                                "重新处理已有缓存（仅缓存）",
                            )
                        }
                    }
                }
            }
            val actionButtons: @Composable () -> Unit = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (hasGeneration) {
                        DesktopTooltip("批量打轴只生成本地草稿。请在「打轴结果」中校对并确认写入。") {
                            DesktopButton(
                                "批量打轴",
                                onGenerate,
                                enabled = actionsEnabled,
                                glyph = DesktopGlyph.Waveform,
                            )
                        }
                    }
                    DesktopButton(
                        "批量写入",
                        onWrite,
                        Modifier.tutorialTarget(BatchTutorialTarget.WRITE),
                        enabled = actionsEnabled,
                        glyph = DesktopGlyph.Edit,
                    )
                    DesktopButton(
                        "缓存歌词",
                        onCache,
                        Modifier.tutorialTarget(BatchTutorialTarget.CACHE),
                        enabled = actionsEnabled,
                        primary = primary,
                        loading = loading,
                    )
                }
            }
            if (wide) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    scopeControls()
                    actionButtons()
                }
            } else {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    scopeControls()
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        actionButtons()
                    }
                }
            }
        }
    }
}

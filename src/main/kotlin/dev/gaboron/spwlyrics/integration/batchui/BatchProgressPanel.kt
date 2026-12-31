package dev.gaboron.spwlyrics.integration.batchui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.application.LyricsBatchState
import dev.gaboron.spwlyrics.integration.composeui.DesktopButton
import dev.gaboron.spwlyrics.integration.tutorialui.tutorialTarget
import dev.gaboron.spwlyrics.integration.workspace.ExportLogsLink
import dev.gaboron.spwlyrics.integration.workspace.LyricsSection
import dev.gaboron.spwlyrics.integration.workspace.LyricsTransition
import dev.gaboron.spwlyrics.integration.workspace.motionMillis
import dev.gaboron.spwlyrics.integration.workspace.progressMotion

/** On-demand task progress card with lifecycle controls anchored beside the status summary. */
@Composable
internal fun BatchProgressPanel(
    state: BatchProcessingState,
    summary: BatchProgressSummary,
    failedTotal: Int,
    retryEnabled: Boolean,
    pauseOrResume: () -> Unit,
    stop: () -> Unit,
    retry: () -> Unit,
    onViewResults: () -> Unit,
    onViewFailed: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progressSpec = progressMotion()
    val succeededTarget = if (summary.selected > 0) {
        ((summary.completed + summary.cached).toFloat() / summary.selected).coerceIn(0f, 1f)
    } else 0f
    val failedTarget = if (summary.selected > 0) {
        (summary.failed.toFloat() / summary.selected).coerceIn(0f, 1f - succeededTarget)
    } else 0f
    val succeededFraction by animateFloatAsState(
        if (!state.active && summary.failed > 0) succeededTarget else summary.progress.coerceIn(0f, 1f),
        progressSpec,
        label = "batch success progress",
    )
    val failedFraction by animateFloatAsState(
        if (!state.active && summary.failed > 0) failedTarget else 0f,
        progressSpec,
        label = "batch failed progress",
    )
    val highlightColor = SaltTheme.colors.highlight
    val errorColor = SaltTheme.colors.error

    LyricsSection(modifier) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LyricsTransition(state.stateText) {
                        Text(
                            it,
                            color = when {
                                state.active -> highlightColor
                                summary.failed > 0 -> errorColor
                                else -> SaltTheme.colors.text
                            },
                        )
                    }
                    Text(
                        "${summary.processed} / ${summary.selected} 首",
                        color = SaltTheme.colors.subText,
                        style = SaltTheme.textStyles.sub,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DesktopButton("查看结果", onViewResults, enabled = !state.busy)
                    AnimatedVisibility(
                        visible = state.active,
                        enter = fadeIn(tween(motionMillis(180))) + expandHorizontally(tween(motionMillis(200))),
                        exit = fadeOut(tween(motionMillis(140))) + shrinkHorizontally(tween(motionMillis(180))),
                    ) {
                        Row(
                            Modifier.tutorialTarget(BatchTutorialTarget.CONTROL),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            DesktopButton(
                                if (state.snapshot.state == LyricsBatchState.PAUSED) "继续处理" else "暂停",
                                pauseOrResume,
                                enabled = !state.busy,
                                primary = true,
                            )
                            DesktopButton("停止", stop, enabled = !state.busy)
                        }
                    }
                    AnimatedVisibility(
                        visible = !state.active && failedTotal > 0,
                        enter = fadeIn(tween(motionMillis(180))) + expandHorizontally(tween(motionMillis(200))),
                        exit = fadeOut(tween(motionMillis(140))) + shrinkHorizontally(tween(motionMillis(180))),
                    ) {
                        Crossfade(failedTotal, animationSpec = tween(motionMillis(140)), label = "retry count") { count ->
                            DesktopButton(
                                "重试失败项 ($count)",
                                retry,
                                Modifier.tutorialTarget(BatchTutorialTarget.RETRY),
                                enabled = retryEnabled,
                            )
                        }
                    }
                }
            }
            Canvas(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(SaltTheme.colors.stroke)) {
                val successWidth = (size.width * succeededFraction).coerceIn(0f, size.width)
                val failedWidth = (size.width * failedFraction).coerceIn(0f, size.width - successWidth)
                if (successWidth > 0f) {
                    drawRect(highlightColor, Offset.Zero, Size(successWidth, size.height))
                }
                if (failedWidth > 0f) {
                    drawRect(errorColor, Offset(successWidth, 0f), Size(failedWidth, size.height))
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "${if (state.snapshot.writingMetadata) "已处理" else "新缓存"} ${summary.completed}",
                    color = SaltTheme.colors.subText,
                    style = SaltTheme.textStyles.sub,
                )
                Text("已有缓存 ${summary.cached}", color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub)
                if (failedTotal > 0) {
                    Text(
                        "失败 ${summary.failed} · 集中排查",
                        Modifier.clip(RoundedCornerShape(4.dp))
                            .clickable(onClick = onViewFailed)
                            .padding(horizontal = 4.dp),
                        color = SaltTheme.colors.error,
                        style = SaltTheme.textStyles.sub,
                    )
                } else {
                    Text(
                        "失败 ${summary.failed}",
                        color = SaltTheme.colors.subText,
                        style = SaltTheme.textStyles.sub,
                    )
                }
                if (failedTotal > 0) ExportLogsLink()
                Text(
                    if (state.snapshot.writingMetadata) "最多同时处理 3 首 · 写入已选择的歌曲数据"
                    else "最多同时处理 3 首 · 只写入插件缓存",
                    color = SaltTheme.colors.subText,
                    style = SaltTheme.textStyles.sub,
                )
            }
        }
    }
}

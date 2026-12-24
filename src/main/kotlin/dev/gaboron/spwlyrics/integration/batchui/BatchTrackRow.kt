package dev.gaboron.spwlyrics.integration.batchui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.*
import com.moriafly.salt.ui.icons.Check
import com.moriafly.salt.ui.icons.SaltIcons
import com.moriafly.salt.ui.icons.Uncheck
import dev.gaboron.spwlyrics.application.LyricsBatchItem
import dev.gaboron.spwlyrics.application.LyricsBatchItemState
import dev.gaboron.spwlyrics.integration.composeui.DesktopGlyph
import dev.gaboron.spwlyrics.integration.composeui.DesktopIconButton
import dev.gaboron.spwlyrics.integration.workspace.lyricsSelection

/** One interaction surface includes the checkbox, metadata and status within the same rounded bounds. */
@Composable
internal fun BatchTrackRow(
    item: LyricsBatchItem,
    checked: Boolean,
    highlighted: Boolean,
    enabled: Boolean,
    edit: () -> Unit,
    select: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().lyricsSelection(highlighted)
            .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = { select() })
            .heightIn(min = SaltTheme.dimens.item)
            .alpha(if (enabled) 1f else .5f)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            rememberVectorPainter(if (checked) SaltIcons.Check else SaltIcons.Uncheck),
            null,
            Modifier.size(SaltTheme.dimens.itemIcon),
            tint = SaltTheme.colors.highlight,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.query.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                item.query.artists.joinToString(" / ").ifBlank { item.query.album },
                color = SaltTheme.colors.subText,
                style = SaltTheme.textStyles.sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        BatchItemStatus(item, Modifier.widthIn(max = 190.dp))
        DesktopIconButton("编辑 ${item.query.title} 的元数据", DesktopGlyph.Edit, edit, enabled = enabled)
    }
}

@Composable
private fun BatchItemStatus(item: LyricsBatchItem, modifier: Modifier) {
    val label = when (item.state) {
        LyricsBatchItemState.WAITING -> "等待处理"
        LyricsBatchItemState.SEARCHING -> "搜索中 ${(item.progress * 100).toInt()}%"
        LyricsBatchItemState.COMPLETED -> if (item.metadataResult != null) "已完成写入检查" else "已缓存"
        LyricsBatchItemState.FAILED -> "需要重试"
        LyricsBatchItemState.CACHED -> "已有缓存"
        LyricsBatchItemState.EXCLUDED -> "未选择"
        LyricsBatchItemState.CANCELLED -> "已停止"
    }
    val targetTint = when (item.state) {
        LyricsBatchItemState.FAILED -> SaltTheme.colors.error
        LyricsBatchItemState.SEARCHING, LyricsBatchItemState.COMPLETED -> SaltTheme.colors.highlight
        else -> SaltTheme.colors.subText
    }
    val targetFill = when (item.state) {
        LyricsBatchItemState.FAILED -> SaltTheme.colors.error.copy(alpha = 0.12f)
        LyricsBatchItemState.SEARCHING, LyricsBatchItemState.COMPLETED -> SaltTheme.colors.highlight.copy(alpha = 0.12f)
        LyricsBatchItemState.CACHED -> SaltTheme.colors.stroke.copy(alpha = 0.35f)
        else -> Color.Transparent
    }
    val targetBorder = when (item.state) {
        LyricsBatchItemState.FAILED -> SaltTheme.colors.error.copy(alpha = 0.35f)
        LyricsBatchItemState.SEARCHING, LyricsBatchItemState.COMPLETED -> SaltTheme.colors.highlight.copy(alpha = 0.35f)
        else -> SaltTheme.colors.stroke.copy(alpha = 0.7f)
    }
    val tint by animateColorAsState(targetTint, tween(180), label = "batch status tint")
    val badgeFill by animateColorAsState(targetFill, tween(180), label = "batch status fill")
    val badgeBorder by animateColorAsState(targetBorder, tween(180), label = "batch status border")
    val detail = if (item.state == LyricsBatchItemState.FAILED) {
        item.message
    } else {
        item.metadataResult ?: listOf(item.source, item.quality)
            .filter(String::isNotBlank)
            .joinToString(" · ")
            .ifBlank { item.stage.ifBlank { item.message } }
    }
    val badgeShape = RoundedCornerShape(6.dp)
    Column(modifier, horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Box(
            Modifier.clip(badgeShape).background(badgeFill).border(1.dp, badgeBorder, badgeShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
        ) {
            Crossfade(label, animationSpec = tween(140), label = "batch status label") { text ->
                Text(text, style = SaltTheme.textStyles.sub, color = tint, maxLines = 1)
            }
        }
        if (detail.isNotBlank()) {
            Text(
                detail,
                color = if (item.state == LyricsBatchItemState.FAILED) SaltTheme.colors.error else SaltTheme.colors.subText,
                style = SaltTheme.textStyles.sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

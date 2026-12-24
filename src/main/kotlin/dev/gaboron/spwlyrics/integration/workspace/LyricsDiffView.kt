package dev.gaboron.spwlyrics.integration.workspace

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import dev.gaboron.spwlyrics.domain.LyricDiffKind
import dev.gaboron.spwlyrics.domain.LyricFieldDiff
import dev.gaboron.spwlyrics.domain.LyricLineDiff
import dev.gaboron.spwlyrics.domain.LyricsDiff
import dev.gaboron.spwlyrics.domain.LyricsDiffHunk
import dev.gaboron.spwlyrics.domain.LyricsDiffResult
import dev.gaboron.spwlyrics.domain.LyricsDiffSection
import dev.gaboron.spwlyrics.domain.LyricsDiffSummary
import dev.gaboron.spwlyrics.domain.NormalizedLyricLine
import dev.gaboron.spwlyrics.domain.TextDiffOp
import dev.gaboron.spwlyrics.domain.TextDiffSpan
import dev.gaboron.spwlyrics.domain.WordChangeOp
import dev.gaboron.spwlyrics.domain.WordTimingChange
import dev.gaboron.spwlyrics.domain.WordTimingDiff
import dev.gaboron.spwlyrics.domain.WordTimingDiffKind

private data class DiffPalette(
    val addAccent: Color,
    val addRowBg: Color,
    val addSpanBg: Color,
    val removeAccent: Color,
    val removeRowBg: Color,
    val removeSpanBg: Color,
    val modifyAccent: Color,
    val modifyBadgeBg: Color,
    val hunkBg: Color,
    val gapBg: Color,
    val gutterText: Color,
)

@Composable
private fun rememberDiffPalette(): DiffPalette {
    val text = SaltTheme.colors.text
    val subText = SaltTheme.colors.subText
    val highlight = SaltTheme.colors.highlight
    val dark = text.luminance() > 0.5f
    return remember(dark, subText, highlight) {
        if (dark) {
            val add = Color(0xFF56D364)
            val remove = Color(0xFFF85149)
            val modify = Color(0xFFE3B341)
            DiffPalette(
                addAccent = add,
                addRowBg = add.copy(alpha = 0.11f),
                addSpanBg = add.copy(alpha = 0.28f),
                removeAccent = remove,
                removeRowBg = remove.copy(alpha = 0.11f),
                removeSpanBg = remove.copy(alpha = 0.28f),
                modifyAccent = modify,
                modifyBadgeBg = modify.copy(alpha = 0.14f),
                hunkBg = highlight.copy(alpha = 0.10f),
                gapBg = subText.copy(alpha = 0.08f),
                gutterText = subText.copy(alpha = 0.72f),
            )
        } else {
            val add = Color(0xFF1A7F37)
            val remove = Color(0xFFCF222E)
            val modify = Color(0xFF9A6700)
            DiffPalette(
                addAccent = add,
                addRowBg = add.copy(alpha = 0.09f),
                addSpanBg = add.copy(alpha = 0.22f),
                removeAccent = remove,
                removeRowBg = remove.copy(alpha = 0.09f),
                removeSpanBg = remove.copy(alpha = 0.22f),
                modifyAccent = modify,
                modifyBadgeBg = modify.copy(alpha = 0.12f),
                hunkBg = highlight.copy(alpha = 0.08f),
                gapBg = subText.copy(alpha = 0.07f),
                gutterText = subText.copy(alpha = 0.75f),
            )
        }
    }
}

private fun formatTime(ms: Long?): String =
    ms?.let { SpwLyricsEncoder.timestamp(it).removePrefix("[").removeSuffix("]") } ?: "--:--.---"

private fun formatDelta(deltaMs: Long): String = if (deltaMs >= 0) "+$deltaMs ms" else "$deltaMs ms"

private fun formatWordRange(startMs: Long?, endMs: Long?): String = when {
    startMs == null && endMs == null -> "无"
    endMs == null -> formatTime(startMs)
    startMs == null -> "→ ${formatTime(endMs)}"
    else -> "${formatTime(startMs)}–${formatTime(endMs)}"
}

/**
 * Renders a semantic git-diff view for two parsed lyrics documents.
 * Shows structured line, inline text, secondary-line, timing, voice, and word-timing changes.
 */
@Composable
internal fun LyricsDiffView(
    diff: LyricsDiffResult,
    resetKey: Any?,
    modifier: Modifier = Modifier,
    oldLabel: String? = null,
    newLabel: String? = null,
    noChangesDetail: String? = null,
    compact: Boolean = false,
) {
    val palette = rememberDiffPalette()
    val listState = rememberLazyListState()
    var showAll by remember(resetKey) { mutableStateOf(false) }
    var expandedGaps by remember(resetKey) { mutableStateOf(emptySet<Int>()) }
    LaunchedEffect(resetKey) { listState.scrollToItem(0) }

    val hasGaps = remember(diff) { diff.sections.any { it is LyricsDiffSection.Gap } }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp)) {
        DiffSummaryBar(
            summary = diff.summary,
            oldLabel = oldLabel,
            newLabel = newLabel,
            hasGaps = hasGaps && diff.hasChanges,
            showAll = showAll,
            onToggleShowAll = { showAll = !showAll },
            palette = palette,
            compact = compact,
        )
        if (!diff.hasChanges) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .background(palette.gapBg).padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("歌词内容无语义差异", color = SaltTheme.colors.text, style = SaltTheme.textStyles.sub, fontWeight = FontWeight.Medium)
                if (!noChangesDetail.isNullOrBlank()) {
                    Text(noChangesDetail, color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub)
                }
            }
            if (!showAll) return@Column
        }
        Box(Modifier.weight(1f, fill = !compact).fillMaxWidth()) {
            SelectionContainer {
                LazyColumn(
                    Modifier.fillMaxWidth().then(if (compact) Modifier else Modifier.fillMaxHeight()).padding(end = 12.dp),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    if (showAll) {
                        items(diff.entries) { entry ->
                            DiffEntryBlock(entry, palette, compact)
                        }
                    } else {
                        diff.sections.forEach { section ->
                            when (section) {
                                is LyricsDiffSection.Gap -> {
                                    if (section.id in expandedGaps) {
                                        items(section.entries) { entry ->
                                            DiffEntryBlock(entry, palette, compact)
                                        }
                                    } else {
                                        item("gap-${section.id}") {
                                            DiffGapRow(section.entries.size, palette) {
                                                expandedGaps = expandedGaps + section.id
                                            }
                                        }
                                    }
                                }
                                is LyricsDiffSection.Hunk -> {
                                    item("hunk-${section.hunk.oldStart}-${section.hunk.newStart}") {
                                        DiffHunkHeader(section.hunk, palette)
                                    }
                                    items(section.hunk.entries) { entry ->
                                        DiffEntryBlock(entry, palette, compact)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

@Composable
private fun DiffSummaryBar(
    summary: LyricsDiffSummary,
    oldLabel: String?,
    newLabel: String?,
    hasGaps: Boolean,
    showAll: Boolean,
    onToggleShowAll: () -> Unit,
    palette: DiffPalette,
    compact: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!oldLabel.isNullOrBlank() || !newLabel.isNullOrBlank()) {
            Text(
                listOfNotNull(oldLabel?.let { "原：$it" }, newLabel?.let { "新：$it" }).joinToString("  →  "),
                color = SaltTheme.colors.subText,
                style = SaltTheme.textStyles.sub,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (summary.addedCount > 0) DiffCountBadge("+${summary.addedCount} 新增", palette.addAccent, palette.addRowBg)
                if (summary.removedCount > 0) DiffCountBadge("-${summary.removedCount} 删除", palette.removeAccent, palette.removeRowBg)
                if (summary.modifiedCount > 0) DiffCountBadge("~${summary.modifiedCount} 修改", palette.modifyAccent, palette.modifyBadgeBg)
                if (!summary.hasChanges) DiffCountBadge("0 处变化", SaltTheme.colors.subText, palette.gapBg)
                if (!compact && summary.modifiedCount > 0) {
                    val details = buildList {
                        if (summary.textChangedCount > 0) add("正文 ${summary.textChangedCount}")
                        if (summary.translationChangedCount > 0) add("译文 ${summary.translationChangedCount}")
                        if (summary.romanizationChangedCount > 0) add("音译 ${summary.romanizationChangedCount}")
                        if (summary.timingChangedCount > 0) add("时间 ${summary.timingChangedCount}")
                        if (summary.voiceChangedCount > 0) add("声部 ${summary.voiceChangedCount}")
                        if (summary.wordTimingChangedCount > 0) add("逐字 ${summary.wordTimingChangedCount}")
                    }
                    if (details.isNotEmpty()) {
                        Text("（${details.joinToString(" · ")}）", color = SaltTheme.colors.subText, style = SaltTheme.textStyles.sub,
                            modifier = Modifier.align(Alignment.CenterVertically))
                    }
                }
            }
            if (hasGaps) {
                Text(
                    if (showAll) "仅看差异" else "显示全部",
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .background(palette.gapBg)
                        .clickable(role = Role.Button, onClick = onToggleShowAll)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    color = SaltTheme.colors.highlight,
                    style = SaltTheme.textStyles.sub,
                )
            }
        }
    }
}

@Composable
private fun DiffCountBadge(text: String, color: Color, background: Color) {
    Text(
        text,
        Modifier.clip(RoundedCornerShape(4.dp)).background(background).padding(horizontal = 6.dp, vertical = 2.dp),
        color = color,
        style = SaltTheme.textStyles.sub,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun DiffHunkHeader(hunk: LyricsDiffHunk, palette: DiffPalette) {
    val label = "@@ -${hunk.oldStart},${hunk.oldCount} +${hunk.newStart},${hunk.newCount} @@"
    Text(
        label,
        Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(palette.hunkBg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        color = SaltTheme.colors.subText,
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
    )
}

@Composable
private fun DiffGapRow(hiddenCount: Int, palette: DiffPalette, onExpand: () -> Unit) {
    Text(
        "⋯ 展开 $hiddenCount 行未变化歌词",
        Modifier.fillMaxWidth().padding(vertical = 3.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(palette.gapBg)
            .clickable(role = Role.Button, onClick = onExpand)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        color = SaltTheme.colors.highlight,
        style = SaltTheme.textStyles.sub,
    )
}

@Composable
private fun DiffEntryBlock(entry: LyricLineDiff, palette: DiffPalette, compact: Boolean) {
    when (entry.kind) {
        LyricDiffKind.EQUAL -> {
            val line = entry.newLine ?: entry.oldLine ?: return
            DiffLineRow(
                oldIndex = entry.oldIndex,
                newIndex = entry.newIndex,
                marker = " ",
                markerColor = palette.gutterText,
                background = Color.Transparent,
                palette = palette,
                compact = compact,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatTime(line.startMs), color = palette.gutterText, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    if (line.duet || line.background) {
                        Text(lyricVoiceLabel(line.duet, line.background), color = palette.gutterText, fontSize = 11.sp)
                    }
                }
                Text(line.text, color = SaltTheme.colors.subText, fontSize = if (compact) 13.sp else 14.sp, lineHeight = 20.sp)
                if (!compact) {
                    listOfNotNull(line.translation, line.romanization).forEach {
                        Text(it, color = palette.gutterText, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                }
            }
        }
        LyricDiffKind.ADDED -> {
            val line = entry.newLine ?: return
            DiffLineRow(
                oldIndex = null,
                newIndex = entry.newIndex,
                marker = "+",
                markerColor = palette.addAccent,
                background = palette.addRowBg,
                palette = palette,
                compact = compact,
            ) {
                MetaLineHeader(line, palette.addAccent, includeWordBadge = true)
                Text(line.text, color = SaltTheme.colors.text, fontSize = if (compact) 13.sp else 14.sp, lineHeight = 20.sp)
                line.translation?.let { Text("译文：$it", color = SaltTheme.colors.subText, fontSize = 12.sp, lineHeight = 18.sp) }
                line.romanization?.let { Text("音译：$it", color = SaltTheme.colors.subText, fontSize = 12.sp, lineHeight = 18.sp) }
            }
        }
        LyricDiffKind.REMOVED -> {
            val line = entry.oldLine ?: return
            DiffLineRow(
                oldIndex = entry.oldIndex,
                newIndex = null,
                marker = "-",
                markerColor = palette.removeAccent,
                background = palette.removeRowBg,
                palette = palette,
                compact = compact,
            ) {
                MetaLineHeader(line, palette.removeAccent, includeWordBadge = true)
                Text(line.text, color = SaltTheme.colors.text, fontSize = if (compact) 13.sp else 14.sp, lineHeight = 20.sp,
                    textDecoration = TextDecoration.LineThrough)
                line.translation?.let { Text("译文：$it", color = SaltTheme.colors.subText, fontSize = 12.sp, lineHeight = 18.sp) }
                line.romanization?.let { Text("音译：$it", color = SaltTheme.colors.subText, fontSize = 12.sp, lineHeight = 18.sp) }
            }
        }
        LyricDiffKind.MODIFIED -> {
            val oldLine = entry.oldLine ?: return
            val newLine = entry.newLine ?: return
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                if (entry.textChanged) {
                    DiffLineRow(
                        oldIndex = entry.oldIndex,
                        newIndex = null,
                        marker = "-",
                        markerColor = palette.removeAccent,
                        background = palette.removeRowBg,
                        palette = palette,
                        compact = compact,
                    ) {
                        Text(
                            buildSpanText(entry.textSpans, TextDiffOp.REMOVED, palette.removeSpanBg, SaltTheme.colors.text),
                            fontSize = if (compact) 13.sp else 14.sp,
                            lineHeight = 20.sp,
                        )
                    }
                    DiffLineRow(
                        oldIndex = null,
                        newIndex = entry.newIndex,
                        marker = "+",
                        markerColor = palette.addAccent,
                        background = palette.addRowBg,
                        palette = palette,
                        compact = compact,
                    ) {
                        Text(
                            buildSpanText(entry.textSpans, TextDiffOp.ADDED, palette.addSpanBg, SaltTheme.colors.text),
                            fontSize = if (compact) 13.sp else 14.sp,
                            lineHeight = 20.sp,
                        )
                        ModifiedDetails(entry, oldLine, newLine, palette, compact)
                    }
                } else {
                    DiffLineRow(
                        oldIndex = entry.oldIndex,
                        newIndex = entry.newIndex,
                        marker = "~",
                        markerColor = palette.modifyAccent,
                        background = palette.modifyBadgeBg.copy(alpha = 0.08f),
                        palette = palette,
                        compact = compact,
                    ) {
                        Text(newLine.text, color = SaltTheme.colors.text, fontSize = if (compact) 13.sp else 14.sp, lineHeight = 20.sp)
                        ModifiedDetails(entry, oldLine, newLine, palette, compact)
                    }
                }
            }
        }
    }
}

@Composable
private fun MetaLineHeader(line: NormalizedLyricLine, accent: Color, includeWordBadge: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val timeText = if (line.endMs != null) "${formatTime(line.startMs)}–${formatTime(line.endMs)}" else formatTime(line.startMs)
        Text(timeText, color = accent, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        if (line.duet || line.background) {
            Text(lyricVoiceLabel(line.duet, line.background), color = SaltTheme.colors.subText, fontSize = 11.sp)
        }
        if (includeWordBadge && line.words.isNotEmpty()) {
            Text("逐字 ${line.words.size}", color = SaltTheme.colors.subText, fontSize = 11.sp)
        }
    }
}

@Composable
private fun ModifiedDetails(
    entry: LyricLineDiff,
    oldLine: NormalizedLyricLine,
    newLine: NormalizedLyricLine,
    palette: DiffPalette,
    compact: Boolean,
) {
    val badges = buildList {
        if (entry.startChanged) {
            val delta = if (oldLine.startMs != null && newLine.startMs != null) " (${formatDelta(newLine.startMs - oldLine.startMs)})" else ""
            add("开始 ${formatTime(oldLine.startMs)} → ${formatTime(newLine.startMs)}$delta")
        }
        if (entry.endChanged) {
            val delta = if (oldLine.endMs != null && newLine.endMs != null) " (${formatDelta(newLine.endMs - oldLine.endMs)})" else ""
            add("结束 ${formatTime(oldLine.endMs)} → ${formatTime(newLine.endMs)}$delta")
        }
        if (entry.voiceChanged) {
            val from = if (oldLine.duet) "对唱 · 右" else "主唱 · 左"
            val to = if (newLine.duet) "对唱 · 右" else "主唱 · 左"
            add("声部 $from → $to")
        }
        if (entry.backgroundChanged) {
            add(if (newLine.background) "改为背景人声" else "改为常规人声")
        }
    }
    if (badges.isNotEmpty()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            badges.forEach { badge ->
                Text(
                    badge,
                    Modifier.clip(RoundedCornerShape(4.dp))
                        .background(palette.modifyBadgeBg)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    color = palette.modifyAccent,
                    fontSize = 11.sp,
                )
            }
        }
    }
    entry.translationDiff?.let { field -> FieldDiffRow("译文", field, palette, compact) }
    entry.romanizationDiff?.let { field -> FieldDiffRow("音译", field, palette, compact) }
    if (entry.wordTimingDiff.kind != WordTimingDiffKind.NONE) {
        WordTimingDiffRow(entry.wordTimingDiff, palette, compact)
    }
}

@Composable
private fun FieldDiffRow(label: String, field: LyricFieldDiff, palette: DiffPalette, compact: Boolean) {
    val size = if (compact) 11.5.sp else 12.sp
    when {
        field.oldValue == null -> Text(
            "+ $label：${field.newValue.orEmpty()}",
            color = palette.addAccent,
            fontSize = size,
            lineHeight = 18.sp,
        )
        field.newValue == null -> Text(
            "- $label：${field.oldValue}",
            color = palette.removeAccent,
            fontSize = size,
            lineHeight = 18.sp,
            textDecoration = TextDecoration.LineThrough,
        )
        else -> Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = palette.removeAccent)) { append("- $label：") }
                    append(buildSpanText(field.spans, TextDiffOp.REMOVED, palette.removeSpanBg, SaltTheme.colors.subText))
                },
                fontSize = size,
                lineHeight = 18.sp,
            )
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = palette.addAccent)) { append("+ $label：") }
                    append(buildSpanText(field.spans, TextDiffOp.ADDED, palette.addSpanBg, SaltTheme.colors.text))
                },
                fontSize = size,
                lineHeight = 18.sp,
            )
        }
    }
}

@Composable
private fun WordTimingDiffRow(diff: WordTimingDiff, palette: DiffPalette, compact: Boolean) {
    if (diff.kind == WordTimingDiffKind.NONE) return
    var expanded by remember(diff) { mutableStateOf(false) }
    val (badgeText, badgeColor, badgeBg) = when (diff.kind) {
        WordTimingDiffKind.NONE -> return
        WordTimingDiffKind.ADDED -> Triple("逐字时间 · 新增 ${diff.newWordCount} 词", palette.addAccent, palette.addRowBg)
        WordTimingDiffKind.REMOVED -> Triple("逐字时间 · 移除 ${diff.oldWordCount} 词", palette.removeAccent, palette.removeRowBg)
        WordTimingDiffKind.UNIFORM_SHIFT -> Triple("逐字时间 · 整体平移", palette.modifyAccent, palette.modifyBadgeBg)
        WordTimingDiffKind.CHANGED -> Triple(
            "逐字时间 · ${diff.changes.size} 处变化（${diff.oldWordCount} → ${diff.newWordCount} 词）",
            palette.modifyAccent,
            palette.modifyBadgeBg,
        )
    }
    Column(Modifier.fillMaxWidth().padding(top = 3.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                badgeText,
                Modifier.clip(RoundedCornerShape(4.dp)).background(badgeBg).padding(horizontal = 7.dp, vertical = 2.dp),
                color = badgeColor,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
            )
            if (diff.kind == WordTimingDiffKind.UNIFORM_SHIFT) {
                val delta = diff.uniformDeltaMs ?: 0L
                Text(
                    formatDelta(delta),
                    Modifier.clip(RoundedCornerShape(4.dp))
                        .background(if (delta >= 0) palette.addRowBg else palette.removeRowBg)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                    color = if (delta >= 0) palette.addAccent else palette.removeAccent,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (!compact && diff.kind == WordTimingDiffKind.CHANGED && diff.changes.size > 6) {
                Text(
                    if (expanded) "收起明细" else "展开全部 ${diff.changes.size} 处",
                    Modifier.clip(RoundedCornerShape(4.dp))
                        .background(palette.gapBg)
                        .clickable(role = Role.Button) { expanded = !expanded }
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                    color = SaltTheme.colors.highlight,
                    fontSize = 11.5.sp,
                )
            }
        }
        if (!compact && diff.kind == WordTimingDiffKind.CHANGED && diff.changes.isNotEmpty()) {
            val shown = if (expanded) diff.changes else LyricsDiff.formatWordChangesPreview(diff, maxItems = 6)
            Row(
                Modifier.fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .clip(RoundedCornerShape(6.dp))
                    .background(palette.gapBg),
            ) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(palette.modifyAccent.copy(alpha = 0.65f)))
                Column(
                    Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    shown.forEachIndexed { index, change ->
                        WordTimingChangeItem(change, palette)
                        if (index < shown.lastIndex) {
                            Box(Modifier.fillMaxWidth().height(1.dp).background(SaltTheme.colors.subText.copy(alpha = 0.10f)))
                        }
                    }
                    val remaining = diff.changes.size - shown.size
                    if (remaining > 0) {
                        Text(
                            "⋯ 还有 $remaining 处逐字变化，点击展开",
                            Modifier.clip(RoundedCornerShape(4.dp))
                                .clickable(role = Role.Button) { expanded = true }
                                .padding(vertical = 2.dp),
                            color = SaltTheme.colors.highlight,
                            fontSize = 11.5.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WordTimingChangeItem(change: WordTimingChange, palette: DiffPalette) {
    val (marker, accent, rowBg) = when (change.op) {
        WordChangeOp.ADDED -> Triple("+", palette.addAccent, palette.addRowBg)
        WordChangeOp.REMOVED -> Triple("-", palette.removeAccent, palette.removeRowBg)
        WordChangeOp.TIMING, WordChangeOp.TEXT_AND_TIMING -> Triple("~", palette.modifyAccent, palette.modifyBadgeBg)
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            marker,
            Modifier.width(12.dp),
            color = accent,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 12.5.sp,
        )
        FlowRow(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Word chip: clearly distinguishes added/removed/replaced word text.
            when (change.op) {
                WordChangeOp.TEXT_AND_TIMING -> Text(
                    buildAnnotatedString {
                        withStyle(
                            SpanStyle(
                                color = palette.removeAccent,
                                background = palette.removeSpanBg,
                                textDecoration = TextDecoration.LineThrough,
                            ),
                        ) { append(change.oldWord.orEmpty()) }
                        withStyle(SpanStyle(color = palette.gutterText)) { append(" → ") }
                        withStyle(
                            SpanStyle(
                                color = palette.addAccent,
                                background = palette.addSpanBg,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        ) { append(change.newWord.orEmpty()) }
                    },
                    Modifier.clip(RoundedCornerShape(4.dp))
                        .background(SaltTheme.colors.subText.copy(alpha = 0.08f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    fontSize = 12.5.sp,
                )
                else -> Text(
                    change.word,
                    Modifier.clip(RoundedCornerShape(4.dp))
                        .background(rowBg)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    color = if (change.op == WordChangeOp.TIMING) SaltTheme.colors.text else accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    textDecoration = if (change.op == WordChangeOp.REMOVED) TextDecoration.LineThrough else null,
                )
            }
            // Highlight only the timing endpoints that actually changed.
            val startChanged = change.oldStartMs != change.newStartMs
            val endChanged = change.oldEndMs != change.newEndMs
            Text(
                buildWordTimeText(change, startChanged, endChanged, palette),
                Modifier.align(Alignment.CenterVertically),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
            // High-contrast millisecond delta pills for quick scanning.
            if (change.op != WordChangeOp.ADDED && change.op != WordChangeOp.REMOVED) {
                val startDelta = change.startDeltaMs?.takeIf { it != 0L }
                val endDelta = change.endDeltaMs?.takeIf { it != 0L }
                if (startDelta != null && startDelta == endDelta) {
                    WordDeltaPill("平移 ${formatDelta(startDelta)}", palette)
                } else {
                    startDelta?.let { WordDeltaPill("起 ${formatDelta(it)}", palette) }
                    endDelta?.let { WordDeltaPill("止 ${formatDelta(it)}", palette) }
                }
            }
        }
    }
}

private fun buildWordTimeText(
    change: WordTimingChange,
    startChanged: Boolean,
    endChanged: Boolean,
    palette: DiffPalette,
): AnnotatedString = buildAnnotatedString {
    when (change.op) {
        WordChangeOp.ADDED -> withStyle(SpanStyle(color = palette.addAccent, fontWeight = FontWeight.Medium)) {
            append(formatWordRange(change.newStartMs, change.newEndMs))
        }
        WordChangeOp.REMOVED -> withStyle(
            SpanStyle(color = palette.removeAccent, textDecoration = TextDecoration.LineThrough),
        ) {
            append(formatWordRange(change.oldStartMs, change.oldEndMs))
        }
        WordChangeOp.TIMING, WordChangeOp.TEXT_AND_TIMING -> when {
            !startChanged && !endChanged -> withStyle(SpanStyle(color = palette.gutterText)) {
                append(formatWordRange(change.newStartMs, change.newEndMs))
            }
            startChanged && !endChanged -> {
                withStyle(SpanStyle(color = palette.gutterText)) { append("起 ") }
                withStyle(SpanStyle(color = palette.removeAccent, background = palette.removeRowBg)) {
                    append(formatTime(change.oldStartMs))
                }
                withStyle(SpanStyle(color = palette.gutterText)) { append(" → ") }
                withStyle(SpanStyle(color = palette.addAccent, background = palette.addRowBg, fontWeight = FontWeight.SemiBold)) {
                    append(formatTime(change.newStartMs))
                }
                withStyle(SpanStyle(color = palette.gutterText)) { append(" · 止 ${formatTime(change.newEndMs)}") }
            }
            !startChanged && endChanged -> {
                withStyle(SpanStyle(color = palette.gutterText)) { append("起 ${formatTime(change.newStartMs)} · 止 ") }
                withStyle(SpanStyle(color = palette.removeAccent, background = palette.removeRowBg)) {
                    append(formatTime(change.oldEndMs))
                }
                withStyle(SpanStyle(color = palette.gutterText)) { append(" → ") }
                withStyle(SpanStyle(color = palette.addAccent, background = palette.addRowBg, fontWeight = FontWeight.SemiBold)) {
                    append(formatTime(change.newEndMs))
                }
            }
            else -> {
                withStyle(SpanStyle(color = palette.removeAccent, background = palette.removeRowBg)) {
                    append(formatWordRange(change.oldStartMs, change.oldEndMs))
                }
                withStyle(SpanStyle(color = palette.gutterText)) { append(" → ") }
                withStyle(SpanStyle(color = palette.addAccent, background = palette.addRowBg, fontWeight = FontWeight.SemiBold)) {
                    append(formatWordRange(change.newStartMs, change.newEndMs))
                }
            }
        }
    }
}

@Composable
private fun WordDeltaPill(text: String, palette: DiffPalette) {
    Text(
        text,
        Modifier.clip(RoundedCornerShape(4.dp))
            .background(palette.modifyBadgeBg)
            .padding(horizontal = 6.dp, vertical = 1.dp),
        color = palette.modifyAccent,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
    )
}

private fun buildSpanText(
    spans: List<TextDiffSpan>,
    side: TextDiffOp,
    highlight: Color,
    normalColor: Color,
): AnnotatedString = buildAnnotatedString {
    for (span in spans) {
        when {
            span.op == TextDiffOp.EQUAL -> withStyle(SpanStyle(color = normalColor)) { append(span.text) }
            span.op == side -> withStyle(SpanStyle(color = normalColor, background = highlight, fontWeight = FontWeight.Medium)) {
                append(span.text)
            }
        }
    }
}

@Composable
private fun DiffLineRow(
    oldIndex: Int?,
    newIndex: Int?,
    marker: String,
    markerColor: Color,
    background: Color,
    palette: DiffPalette,
    compact: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(background)
            .padding(horizontal = if (compact) 6.dp else 8.dp, vertical = if (compact) 4.dp else 6.dp),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        val numberWidth = if (compact) 24.dp else 28.dp
        Text(
            oldIndex?.toString().orEmpty(),
            Modifier.width(numberWidth),
            color = palette.gutterText,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 1,
        )
        Text(
            newIndex?.toString().orEmpty(),
            Modifier.width(numberWidth),
            color = palette.gutterText,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 1,
        )
        Text(
            marker,
            Modifier.width(12.dp),
            color = markerColor,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            maxLines = 1,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp), content = content)
    }
}

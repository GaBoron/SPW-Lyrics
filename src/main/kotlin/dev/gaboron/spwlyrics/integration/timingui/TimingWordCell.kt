package dev.gaboron.spwlyrics.integration.timingui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.codec.LyricEditTime
import dev.gaboron.spwlyrics.integration.composeui.desktopControlMotion

@Composable
internal fun TimingWordCell(text: String, start: String?, end: String?, reading: String?, showSubtitle: Boolean,
    selected: Boolean, playing: Boolean, enabled: Boolean,
    choose: () -> Unit, modifier: Modifier = Modifier) {
    val selection by animateFloatAsState(if (selected) .27f else 0f, tween(if (selected) 20 else 90), label = "selected word")
    val activity by animateFloatAsState(if (playing) .11f else 0f, tween(if (playing) 20 else 90), label = "playing word")
    val fill = SaltTheme.colors.highlight.copy(alpha = maxOf(selection, activity))
    val edge by animateColorAsState(if (selected) SaltTheme.colors.highlight else SaltTheme.colors.stroke,
        tween(if (selected) 30 else 120), label = "timing cursor")
    val edgeWidth by animateDpAsState(if (selected) 2.dp else 1.dp, tween(if (selected) 40 else 120), label = "timing cursor width")
    Column(modifier.widthIn(min = 94.dp, max = 220.dp).width(IntrinsicSize.Max)
        .clip(SaltTheme.shapes.small).background(fill).border(edgeWidth, edge, SaltTheme.shapes.small)
        .desktopControlMotion(enabled).selectable(selected, enabled = enabled, role = Role.Button, onClick = choose)
        .semantics { stateDescription = when { selected && playing -> "已选中，正在播放"; selected -> "已选中"; playing -> "正在播放"; else -> "未选中" } }
        .padding(horizontal = 8.dp, vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (start != null) TimingTimeLabel(start, start = true)
        Text(text, fontSize = 22.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(vertical = 2.dp))
        if (showSubtitle) Box(Modifier.heightIn(min = 16.dp), contentAlignment = Alignment.Center) {
            if (reading != null) Text(reading, style = SaltTheme.textStyles.sub.copy(fontSize = 12.sp),
                color = SaltTheme.colors.subText, maxLines = 1)
        }
        if (end != null) TimingTimeLabel(end, start = false)
    }
}

@Composable
internal fun TimingTimeLabel(value: String, start: Boolean) {
    val text = remember(value) { runCatching { LyricEditTime.format(LyricEditTime.parse(value)) }.getOrDefault(value).ifBlank { "--:--.---" } }
    val dark = SaltTheme.configs.isDarkTheme
    val ink = if (start) { if (dark) Color(0xFF88D9B8) else Color(0xFF176847) }
        else { if (dark) Color(0xFFF0A2B3) else Color(0xFF992E49) }
    Text(text, color = ink, style = SaltTheme.textStyles.sub.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            maxLines = 1, modifier = Modifier.clip(SaltTheme.shapes.small).background(ink.copy(alpha = .13f))
                .padding(horizontal = 4.dp, vertical = 2.dp))
}

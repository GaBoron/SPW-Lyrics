package dev.gaboron.spwlyrics.integration.workspace

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text

@Composable
internal fun LyricsTabs(labels: List<String>, selected: Int, select: (Int) -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    if (labels.isEmpty()) return
    val horizontal by animateDpAsState(if (compact) 8.dp else 12.dp, tween(motionMillis(220)), label = "tab padding")
    val vertical by animateDpAsState(if (compact) 4.dp else 12.dp, tween(motionMillis(220)), label = "tab height")
    val gap by animateDpAsState(if (compact) 4.dp else 8.dp, tween(motionMillis(220)), label = "tab gap")
    val bounds = remember(labels) { mutableStateMapOf<Int, Pair<Float, Int>>() }
    // Animate selection in tab coordinates so resizing and compact mode never lag the labels.
    val position by animateFloatAsState(
        selected.toFloat(),
        if (LocalReducedMotion.current) snap() else spring(dampingRatio = 1f, stiffness = 720f),
        label = "tab indicator",
    )
    val highlight = SaltTheme.colors.highlight
    Row(modifier.horizontalScroll(rememberScrollState()).selectableGroup().drawBehind {
        val index = position.coerceIn(0f, labels.lastIndex.toFloat())
        val start = index.toInt()
        val from = bounds[start] ?: return@drawBehind
        val to = bounds[start + 1] ?: from
        val left = lerp(from.first, to.first, index - start)
        val width = lerp(from.second.toFloat(), to.second.toFloat(), index - start)
        val height = 2.dp.toPx()
        drawRect(highlight, Offset(left, size.height - height), Size(width, height))
    }, horizontalArrangement = Arrangement.spacedBy(gap)) {
        labels.forEachIndexed { index, label ->
            val active = selected == index
            val color by animateColorAsState(if (active) SaltTheme.colors.text else SaltTheme.colors.subText, tween(160), label = "tab ink")
            Box(Modifier.onPlaced { coordinates ->
                val value = coordinates.positionInParent().x to coordinates.size.width
                if (bounds[index] != value) bounds[index] = value
            }.clip(SaltTheme.shapes.medium).selectable(active, role = Role.Tab) { select(index) }
                .padding(horizontal = horizontal, vertical = vertical).padding(bottom = 2.dp)) {
                Text(label, color = color, fontWeight = FontWeight.Medium)
            }
        }
    }
}

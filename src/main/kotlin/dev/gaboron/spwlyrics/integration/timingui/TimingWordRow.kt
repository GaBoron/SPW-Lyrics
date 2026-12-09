package dev.gaboron.spwlyrics.integration.timingui

import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Text
import dev.gaboron.spwlyrics.application.PlayingTimingWords
import dev.gaboron.spwlyrics.codec.TimingPronunciation
import dev.gaboron.spwlyrics.codec.TimingWordAlignment
import dev.gaboron.spwlyrics.domain.*
import dev.gaboron.spwlyrics.integration.workspace.LyricsStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Center only the requested word, clamping naturally at either end of the row. */
@Composable
internal fun TimingWordRow(line: EditableLyricLine, state: TimingEditorState, target: TimingCursor?,
    playing: PlayingTimingWords, showPronunciation: Boolean, useJapanese: Boolean, choose: (TimingCursor) -> Unit,
    prepareAt: (Int) -> Unit, modifier: Modifier) {
    val scroll = rememberScrollState()
    val bounds = remember(line.id) { mutableStateMapOf<Int, Pair<Int, Int>>() }
    var width by remember { mutableIntStateOf(0) }
    val word = target?.takeIf { it.lineId == line.id }?.word
    val location = bounds[word]
    val wordTextRanges = line.words.map { it.text to it.textRange }
    val alignment = remember(line.text, wordTextRanges) { TimingWordAlignment.from(line) }
    var pieces by remember(line.text, showPronunciation, useJapanese) { mutableStateOf(emptyList<TimingPronunciation.Piece>()) }
    LaunchedEffect(line.text, showPronunciation, useJapanese) {
        if (showPronunciation && TimingPronunciation.canShow(line.text, useJapanese)) {
            pieces = withContext(Dispatchers.Default) { TimingPronunciation.pieces(line.text, useJapanese) }
        }
    }
    val readings = remember(pieces, alignment) {
        if (pieces.isEmpty() || alignment == null) emptyList() else TimingPronunciation.wordReadings(alignment.ranges, pieces)
    }
    val showSubtitle = readings.any { it != null }
    LaunchedEffect(word, location, width, scroll.maxValue) {
        if (location != null && width > 0 && scroll.maxValue != Int.MAX_VALUE) {
            val center = location.first + location.second / 2
            scroll.animateScrollTo((center - width / 2).coerceIn(0, scroll.maxValue), tween(110))
        }
    }
    Row(modifier.onSizeChanged { width = it.width }.horizontalScroll(scroll).padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        if (line.words.isEmpty()) {
            if (pieces.any { it.reading != null }) {
                for (piece in pieces) {
                    val reading = piece.reading
                    if (reading == null) UntimedText(piece.text)
                    else TimingWordCell(piece.text, null, null, reading, showSubtitle = true, selected = false, playing = false,
                        enabled = !state.busy && !state.preparing, choose = { prepareAt(piece.start) })
                }
            } else Column(Modifier.padding(12.dp)) {
                Text(line.text)
                LyricsStatus(if (state.busy || state.preparing) "正在准备逐字内容…" else "点击上方“分词”准备逐字内容。")
            }
        }
        line.words.forEachIndexed { index, value ->
            if (value.text.isNotBlank()) key(line.id, index) {
                UntimedText(alignment?.gaps?.get(index).orEmpty())
                val cursor = TimingCursor(line.id, index)
                TimingWordCell(value.text, value.start, value.end, readings.getOrNull(index), showSubtitle,
                    state.cursor == cursor, cursor in playing.cursors, !state.busy, { choose(cursor) },
                    Modifier.onGloballyPositioned {
                        val next = it.positionInParent().x.roundToInt() to it.size.width
                        if (bounds[index] != next) bounds[index] = next
                    })
            }
        }
        if (line.words.isNotEmpty()) UntimedText(alignment?.gaps?.last() ?: line.text)
    }
}

@Composable
private fun UntimedText(text: String) {
    if (text.isNotBlank()) Text(text, Modifier.widthIn(max = 220.dp).padding(horizontal = 8.dp))
}

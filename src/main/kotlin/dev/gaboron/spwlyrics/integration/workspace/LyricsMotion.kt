package dev.gaboron.spwlyrics.integration.workspace

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.sun.jna.Function
import com.sun.jna.Platform
import com.sun.jna.ptr.IntByReference

internal val LocalReducedMotion = staticCompositionLocalOf { false }

// Query once per workspace opening. The host supplies JNA on Windows.
internal fun prefersReducedMotion(): Boolean = runCatching {
    if (!Platform.isWindows()) return false
    val enabled = IntByReference()
    val query = Function.getFunction("user32", "SystemParametersInfoW", Function.ALT_CONVENTION)
    val getClientAreaAnimation = 0x1042
    query.invokeInt(arrayOf(getClientAreaAnimation, 0, enabled, 0)) != 0 && enabled.value == 0
}.getOrDefault(false)

@Composable
internal fun motionMillis(duration: Int) = if (LocalReducedMotion.current) 0 else duration

// Retarget from the current velocity even when several updates arrive in one frame.
@Composable
internal fun progressMotion(): FiniteAnimationSpec<Float> =
    if (LocalReducedMotion.current) snap()
    else spring(dampingRatio = 1f, stiffness = 600f, visibilityThreshold = .0005f)

/** Reveal from the edge attached to the trigger, keeping the opposite edge free to move. */
@Composable
internal fun LyricsDisclosure(
    visible: Boolean,
    modifier: Modifier = Modifier,
    anchor: Alignment.Vertical = Alignment.Top,
    content: @Composable () -> Unit,
) {
    val reduced = LocalReducedMotion.current
    AnimatedVisibility(
        visible, modifier,
        enter = if (reduced) EnterTransition.None else
            expandVertically(tween(220, easing = LinearOutSlowInEasing), expandFrom = anchor) + fadeIn(tween(150)),
        exit = if (reduced) ExitTransition.None else
            shrinkVertically(tween(180), shrinkTowards = anchor) + fadeOut(tween(110)),
    ) { content() }
}

@Composable
internal fun LyricsLeadingPane(visible: Boolean, content: @Composable () -> Unit) {
    val duration = motionMillis(220)
    AnimatedVisibility(
        visible,
        enter = fadeIn(tween(motionMillis(160))) + expandHorizontally(tween(duration), Alignment.Start),
        exit = fadeOut(tween(motionMillis(110))) + shrinkHorizontally(tween(duration), Alignment.Start),
    ) { content() }
}

/** Short, bounded transitions respond to navigation without moving the surrounding layout. */
@Composable
@OptIn(ExperimentalAnimationApi::class)
internal fun <T> LyricsTransition(value: T, modifier: Modifier = Modifier, initialValue: T = value,
    content: @Composable (T) -> Unit) {
    // An explicit initial value also animates a workspace first mounted with an active session.
    val state = remember { MutableTransitionState(initialValue) }
    state.targetState = value
    val transition = rememberTransition(state, label = "lyrics content")
    transition.Crossfade(modifier, animationSpec = tween(motionMillis(160)), content = content)
}

/** Adjacent tabs share a horizontal axis, including when a user reverses an unfinished transition. */
@Composable
internal fun <T> LyricsPageTransition(value: T, order: (T) -> Int, modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit) {
    val travel = with(LocalDensity.current) { 32.dp.roundToPx() }
    val reduced = LocalReducedMotion.current
    AnimatedContent(value, modifier.clipToBounds(), label = "lyrics page", transitionSpec = {
        val sign = order(targetState).compareTo(order(initialState))
        val enter = slideInHorizontally(tween(220, easing = LinearOutSlowInEasing)) {
            sign * minOf(travel, it / 10)
        }
        val exit = slideOutHorizontally(tween(160, easing = FastOutLinearInEasing)) {
            -sign * minOf(travel, it / 10) / 2
        }
        if (reduced) (EnterTransition.None togetherWith ExitTransition.None).using(null)
        else ((enter + fadeIn(tween(170))) togetherWith (exit + fadeOut(tween(110)))).using(null)
    }) { content(it) }
}

/** Animate both replacement content and the space it occupies. */
@Composable
internal fun <T> LyricsLayoutTransition(value: T, modifier: Modifier = Modifier,
    contentKey: (T) -> Any? = { it }, content: @Composable (T) -> Unit) {
    val reduced = LocalReducedMotion.current
    val lift = with(LocalDensity.current) { 10.dp.roundToPx() }
    AnimatedContent(value, modifier, contentKey = contentKey, label = "lyrics layout",
        transitionSpec = {
            if (reduced) (EnterTransition.None togetherWith ExitTransition.None).using(null)
            else ((fadeIn(tween(160)) + slideInVertically(tween(220)) { minOf(it / 8, lift) }) togetherWith
                (fadeOut(tween(120)) + slideOutVertically(tween(180)) { -minOf(it / 8, lift) })).using(
                SizeTransform(clip = true, sizeAnimationSpec = { _, _ -> tween(220) }))
        }, content = { content(it) })
}

@Composable
internal fun Modifier.lyricsSelection(selected: Boolean): Modifier {
    val color by animateColorAsState(if (selected) SaltTheme.colors.highlight.copy(alpha = .12f) else Color.Transparent,
        tween(160), label = "lyrics selection")
    val shape = SaltTheme.shapes.medium
    return background(color, shape).clip(shape)
}

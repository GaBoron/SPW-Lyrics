package com.spw.lyrics.timing

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocal
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.screen.TitleBarButton

@Composable
internal fun rememberHostNavigator(): Any? {
    val localNav = remember {
        runCatching {
            val cls = Class.forName(SpwHostSymbols.APP_NAVIGATION_CLASS)
            cls.getMethod("getLocalNavigator").invoke(null) as? CompositionLocal<*>
        }.onFailure { err ->
            TimingLog.warnOnce("host-local-navigator", "获取宿主 LocalNavigator 失败", err)
        }.getOrNull()
    } ?: return null
    return localNav.current
}

@Composable
internal fun rememberCurrentHostRoute(): Any? {
    val navigator = rememberHostNavigator() ?: return null
    return runCatching {
        val backStack = navigator.javaClass.getMethod("getNavBackStack").invoke(navigator) as? List<*>
        backStack?.lastOrNull()
    }.getOrNull()
}

@Suppress("UNCHECKED_CAST")
private fun nudgeHostNavBackStack(navigator: Any) {
    runCatching {
        val backStack = navigator.javaClass.getMethod("getNavBackStack").invoke(navigator) as? MutableList<Any?> ?: return
        if (backStack.isNotEmpty()) {
            val last = backStack[backStack.lastIndex]
            Snapshot.withMutableSnapshot {
                backStack.add(last)
                backStack.removeAt(backStack.lastIndex)
            }
        }
    }
}

private fun notifyOtherPluginsToLeave(navigator: Any) {
    runCatching {
        val backStack = navigator.javaClass.getMethod("getNavBackStack").invoke(navigator) as? List<*> ?: return
        val current = backStack.lastOrNull() ?: return
        val routeCls = Class.forName(SpwHostSymbols.SCREEN_ROUTE_CLASS, false, navigator.javaClass.classLoader)
        val navigateMethod = navigator.javaClass.getMethod("navigate", routeCls)
        EmbeddedUiHooks.isSelfNavigationDispatching = true
        try {
            navigateMethod.invoke(navigator, current)
        } finally {
            EmbeddedUiHooks.isSelfNavigationDispatching = false
        }
    }
}

internal fun openHostPluginConfigPage(navigator: Any?): Boolean {
    if (navigator == null) return false
    return runCatching {
        val cl = navigator.javaClass.classLoader
        val modCfgCls = Class.forName(SpwHostSymbols.MOD_CONFIG_ROUTE_CLASS, false, cl)
        val route = modCfgCls.getConstructor(String::class.java).newInstance("com.spw.lyrics.timing")
        val routeCls = Class.forName(SpwHostSymbols.SCREEN_ROUTE_CLASS, false, cl)
        navigator.javaClass.getMethod("navigate", routeCls).invoke(navigator, route)
        true
    }.getOrDefault(false)
}

@Composable
internal fun HostSidebarSelectionSync(isOpen: Boolean, openTriggerSeq: Int = 0) {
    val navigator = rememberHostNavigator()
    var lastObservedOpen by remember { mutableStateOf(isOpen) }
    var lastObservedSeq by remember { mutableStateOf(openTriggerSeq) }
    LaunchedEffect(isOpen, openTriggerSeq, navigator) {
        val openedOrReopened = isOpen && (!lastObservedOpen || openTriggerSeq != lastObservedSeq)
        val closed = !isOpen && lastObservedOpen
        if (navigator != null && (openedOrReopened || closed)) {
            lastObservedOpen = isOpen
            lastObservedSeq = openTriggerSeq
            if (openedOrReopened) {
                notifyOtherPluginsToLeave(navigator)
            }
            nudgeHostNavBackStack(navigator)
        }
    }
}

private data class HostSidebarStyleSnapshot(
    val selectedBg: Color,
    val hoverBg: Color,
    val textColor: Color,
    val selectedTextColor: Color,
    val textStyle: TextStyle,
    val selectedTextStyle: TextStyle,
    val showIndicator: Boolean
)

@Composable
private fun rememberHostSidebarStyle(palette: TimingPalette): HostSidebarStyleSnapshot {
    val defaultTextStyle = SaltTheme.textStyles.main.copy(fontWeight = FontWeight.Normal)
    val fallbackBg = SaltTheme.colors.subText.copy(alpha = 0.05f).let {
        if (it.alpha > 0f) it else palette.sidebarSelectedBg
    }
    val fallback = HostSidebarStyleSnapshot(
        selectedBg = fallbackBg,
        hoverBg = fallbackBg,
        textColor = SaltTheme.colors.text,
        selectedTextColor = SaltTheme.colors.text,
        textStyle = defaultTextStyle,
        selectedTextStyle = defaultTextStyle,
        showIndicator = true
    )

    val styleLocal = remember {
        runCatching {
            val layoutCls = Class.forName(SpwHostSymbols.SIDEBAR_ITEM_LAYOUT_CLASS)
            layoutCls.getMethod(SpwHostSymbols.SIDEBAR_ITEM_STYLE_LOCAL_GETTER).invoke(null) as? CompositionLocal<*>
        }.getOrNull()
    }
    val styleObj = styleLocal?.current ?: return fallback

    val prevBypass = EmbeddedUiHooks.bypassSidebarStyleMask
    EmbeddedUiHooks.bypassSidebarStyleMask = true
    return try {
        val cls = styleObj.javaClass
        val bgMethod = cls.getMethod(SpwHostSymbols.SIDEBAR_STYLE_BG_METHOD, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val textColorMethod = cls.getMethod(SpwHostSymbols.SIDEBAR_STYLE_TEXT_COLOR_METHOD, Boolean::class.javaPrimitiveType)
        val textStyleMethod = cls.getMethod(SpwHostSymbols.SIDEBAR_STYLE_TEXT_STYLE_METHOD, Boolean::class.javaPrimitiveType)
        val indicatorMethod = cls.getMethod(SpwHostSymbols.SIDEBAR_STYLE_INDICATOR_METHOD)

        val selectedBg = Color((bgMethod.invoke(styleObj, true, false) as Long).toULong())
        val hoverBg = Color((bgMethod.invoke(styleObj, false, true) as Long).toULong())
        val textColor = Color((textColorMethod.invoke(styleObj, false) as Long).toULong())
        val selectedTextColor = Color((textColorMethod.invoke(styleObj, true) as Long).toULong())
        val textStyle = textStyleMethod.invoke(styleObj, false) as? TextStyle ?: fallback.textStyle
        val selectedTextStyle = textStyleMethod.invoke(styleObj, true) as? TextStyle ?: fallback.selectedTextStyle
        val showIndicator = indicatorMethod.invoke(styleObj) as? Boolean ?: true

        HostSidebarStyleSnapshot(
            selectedBg = if (selectedBg == Color.Unspecified) fallback.selectedBg else selectedBg,
            hoverBg = if (hoverBg == Color.Unspecified) fallback.hoverBg else hoverBg,
            textColor = if (textColor == Color.Unspecified) fallback.textColor else textColor,
            selectedTextColor = if (selectedTextColor == Color.Unspecified) fallback.selectedTextColor else selectedTextColor,
            textStyle = textStyle,
            selectedTextStyle = selectedTextStyle,
            showIndicator = showIndicator
        )
    } catch (_: Exception) {
        fallback
    } finally {
        EmbeddedUiHooks.bypassSidebarStyleMask = prevBypass
    }
}

@Composable
internal fun EmbeddedSidebarEntry(
    selected: Boolean,
    onClick: () -> Unit,
    onHostRouteChanged: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val palette = rememberTimingPalette()
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()

    val currentHostRoute = rememberCurrentHostRoute()
    var routeWhenOpened by remember { mutableStateOf<Any?>(null) }
    LaunchedEffect(selected) {
        routeWhenOpened = if (selected) currentHostRoute else null
    }
    LaunchedEffect(currentHostRoute) {
        if (selected && routeWhenOpened != null && currentHostRoute != routeWhenOpened) {
            onHostRouteChanged()
        }
    }

    val sidebarStyle = rememberHostSidebarStyle(palette)
    val targetBg = when {
        selected -> sidebarStyle.selectedBg
        isHovered -> sidebarStyle.hoverBg
        else -> Color.Transparent
    }
    val bg by animateColorAsState(targetValue = targetBg, animationSpec = timingTween(140))
    val labelColor = if (selected) sidebarStyle.selectedTextColor else sidebarStyle.textColor
    val labelStyle = if (selected) sidebarStyle.selectedTextStyle else sidebarStyle.textStyle
    val dimens = SaltTheme.dimens

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = dimens.padding, vertical = 2.dp)
            .clip(SaltTheme.shapes.medium)
            .background(bg)
            .heightIn(min = 36.dp, max = 36.dp)
            .hoverable(interactionSource = interactionSource)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(28.dp),
                contentAlignment = Alignment.Center
            ) {
                LyricsTimingIcon(size = dimens.itemIcon)
            }
            Spacer(Modifier.width(dimens.padding))
            Text(
                text = "逐字打轴",
                modifier = Modifier.weight(1f),
                color = labelColor,
                style = labelStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        AnimatedVisibility(
            visibleState = timingVisibilityState(selected && sidebarStyle.showIndicator),
            enter = fadeIn(timingTween(150)) + expandVertically(timingTween(160), expandFrom = Alignment.CenterVertically),
            exit = shrinkVertically(timingTween(130), shrinkTowards = Alignment.CenterVertically) + fadeOut(timingTween(130)),
            modifier = Modifier.align(Alignment.CenterStart)
        ) {
            Spacer(
                modifier = Modifier
                    .size(width = 3.dp, height = 16.dp)
                    .clip(CircleShape)
                    .background(SaltTheme.colors.highlight)
            )
        }
    }
}

@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun EmbeddedTopBarEntry(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    TitleBarButton(
        onClick = onClick,
        modifier = modifier
    ) {
        LyricsTimingIcon(size = SaltTheme.dimens.itemIcon)
    }
}

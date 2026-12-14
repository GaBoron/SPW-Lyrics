@file:OptIn(UnstableSaltUiApi::class)

package com.spw.lyrics.timing

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moriafly.salt.ui.Button
import com.moriafly.salt.ui.ButtonAppearance
import com.moriafly.salt.ui.ControlSize
import com.moriafly.salt.ui.SaltColors
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.moriafly.salt.ui.UnstableSaltUiApi
import com.moriafly.salt.ui.screen.BasicScreenDefaults
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

internal val LocalTimingReducedMotion = staticCompositionLocalOf { false }

@Composable
internal fun <T> timingTween(durationMillis: Int): TweenSpec<T> =
    tween(durationMillis = if (LocalTimingReducedMotion.current) 0 else durationMillis)

@Composable
internal fun timingVisibilityState(visible: Boolean): MutableTransitionState<Boolean> {
    val reduced = LocalTimingReducedMotion.current
    return remember(reduced, reduced && visible) { MutableTransitionState(visible) }
        .also { it.targetState = visible }
}

internal data class TimingPalette(
    val isDark: Boolean,
    val fontFamily: FontFamily? = null,
    val canvasBg: Color,
    val cardBg: Color,
    val inputBg: Color,
    val subtleBg: Color,
    val hoverBg: Color,
    val sidebarSelectedBg: Color,
    val border: Color,
    val borderSubtle: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val accentText: Color,
    val success: Color,
    val warn: Color,
    val error: Color
)

private val LightTimingPalette = TimingPalette(
    isDark = false,
    canvasBg = Color(0xFFF8F8F8),
    cardBg = Color(0x80FFFFFF),
    inputBg = Color(0x88FFFFFF),
    subtleBg = Color(0x0A000000),
    hoverBg = Color(0x14000000),
    sidebarSelectedBg = Color(0x0D000000),
    border = Color(0x1A000000),
    borderSubtle = Color(0x10000000),
    textPrimary = Color(0xFF1E1715),
    textSecondary = Color(0xFF686868),
    textMuted = Color(0x7A000000),
    accent = Color(0xFF0470E6),
    accentSoft = Color(0x1A0470E6),
    accentBorder = Color(0x4D0470E6),
    accentText = Color(0xFF0470E6),
    success = Color(0xFF16A34A),
    warn = Color(0xFFD97706),
    error = Color(0xFFDC2626)
)

private val DarkTimingPalette = TimingPalette(
    isDark = true,
    canvasBg = Color(0xFF232323),
    cardBg = Color(0x08FFFFFF),
    inputBg = Color(0x10FFFFFF),
    subtleBg = Color(0x0CFFFFFF),
    hoverBg = Color(0x18FFFFFF),
    sidebarSelectedBg = Color(0x14FFFFFF),
    border = Color(0x1AEBEEF1),
    borderSubtle = Color(0x10EBEEF1),
    textPrimary = Color(0xFFEBEEF1),
    textSecondary = Color(0xBFE1E6EB),
    textMuted = Color(0x78E1E6EB),
    accent = Color(0xFF0088FF),
    accentSoft = Color(0x244CC2FF),
    accentBorder = Color(0x554CC2FF),
    accentText = Color(0xFF4CC2FF),
    success = Color(0xFF22C55E),
    warn = Color(0xFFF59E0B),
    error = Color(0xFFEF4444)
)

internal object HostThemeMembers {
    private val types = ConcurrentHashMap<String, Class<*>>()
    private val methods = ConcurrentHashMap<String, Method>()

    fun type(name: String): Class<*> = types.computeIfAbsent(name) { Class.forName(it) }

    fun method(owner: Class<*>, name: String, vararg params: Class<*>): Method {
        val key = "${owner.name}#$name(${params.joinToString(",") { it.name }})"
        return methods.computeIfAbsent(key) { owner.getMethod(name, *params) }
    }
}

private fun readHostWindowStyleName(): String = runCatching {
    val cls = HostThemeMembers.type(SpwHostSymbols.APP_CONFIG_CLASS)
    val instance = cls.getField("INSTANCE").get(null)
    HostThemeMembers.method(cls, "getSpwWindowStyle").invoke(instance)?.toString().orEmpty()
}.getOrDefault("None")

private fun hasHostCustomWallpaper(): Boolean = runCatching {
    val cls = HostThemeMembers.type(SpwHostSymbols.APP_CONFIG_CLASS)
    val instance = cls.getField("INSTANCE").get(null)
    val path = HostThemeMembers.method(cls, "getWallpaperFilePath").invoke(instance) as? String
    path?.isNotBlank() == true
}.getOrDefault(false)

@OptIn(InternalComposeApi::class)
@Composable
internal fun rememberHostMainContentTint(): Color? {
    val composer = currentComposer
    return runCatching {
        val cls = HostThemeMembers.type(SpwHostSymbols.MAIN_CONTENT_TINT_CLASS)
        val raw = (HostThemeMembers.method(cls, SpwHostSymbols.MAIN_CONTENT_TINT_METHOD, Composer::class.java)
            .invoke(null, composer) as? Long) ?: return null
        if (raw == 0L || raw == 16L) null else Color(raw.toULong())
    }.getOrNull()
}

/**
 * 读取 SaltUI 3.1.0 原生页面顶部安全边距与标准 56dp DesktopTitleBar 高度。
 */
@OptIn(UnstableSaltUiApi::class)
@Composable
internal fun rememberHostScreenHeaderMetrics(): Pair<Dp, Dp> {
    val topInset = BasicScreenDefaults.ContentPadding.calculateTopPadding()
    return topInset to 56.dp
}

/**
 * 直接从宿主 SaltUI [SaltTheme] 读取色彩、深浅色与字体族，
 * 当主路由隐藏 Hook 生效时直接采用透明画布（与 Aura 一致透出 SPW 8 种窗口材质与自定义壁纸）；
 * 若未安装隐藏 Hook 则使用不透明合成画布兜底，避免底层页面透字。
 */
@Composable
internal fun rememberTimingPalette(): TimingPalette {
    val saltColors: SaltColors = SaltTheme.colors
    val hostDark = SaltTheme.configs.isDarkTheme
    val fontFamily = SaltTheme.textStyles.main.fontFamily
    val contentTint = rememberHostMainContentTint()
    val windowStyle = readHostWindowStyleName()
    val isTranslucentBackdrop = (windowStyle.isNotBlank() && windowStyle != "None") || hasHostCustomWallpaper()
    val useTransparentCanvas = EmbeddedUiHooks.isHostContentHiddenHookActive

    if (!hostDark) {
        val baseBg = saltColors.background.takeIf { it.alpha >= 0.95f } ?: Color(0xFFF3F3F3)
        val fallbackCanvas = (contentTint ?: Color(0x64FFFFFF)).compositeOver(baseBg)
        val canvasBg = if (useTransparentCanvas) Color.Transparent else fallbackCanvas
        val highlight = saltColors.highlight
        val border = saltColors.stroke.let { s -> if (s.alpha < 0.08f) Color(0x1A000000) else s }
        val hover = saltColors.subText.copy(alpha = 0.06f)
        return LightTimingPalette.copy(
            fontFamily = fontFamily,
            canvasBg = canvasBg,
            cardBg = saltColors.subBackground,
            inputBg = if (isTranslucentBackdrop) Color(0x88FFFFFF) else saltColors.subBackground,
            hoverBg = hover,
            border = border,
            borderSubtle = border.copy(alpha = (border.alpha * 0.6f).coerceAtLeast(0.06f)),
            textPrimary = saltColors.text,
            textSecondary = saltColors.subText,
            textMuted = saltColors.text.copy(alpha = 0.48f),
            accent = highlight,
            accentSoft = highlight.copy(alpha = 0.12f),
            accentBorder = highlight.copy(alpha = 0.34f),
            accentText = highlight,
            success = saltColors.success,
            warn = saltColors.warning,
            error = saltColors.error
        )
    }

    val baseBg = saltColors.background.takeIf { it.alpha >= 0.95f } ?: Color(0xFF202020)
    val fallbackCanvas = (contentTint ?: Color(0x1E3A3A3A)).compositeOver(baseBg)
    val canvasBg = if (useTransparentCanvas) Color.Transparent else fallbackCanvas
    val highlight = saltColors.highlight
    val border = saltColors.stroke.let { s -> if (s.alpha < 0.08f) Color(0x1AEBEEF1) else s }
    val hover = saltColors.subText.copy(alpha = 0.08f)
    return DarkTimingPalette.copy(
        fontFamily = fontFamily,
        canvasBg = canvasBg,
        cardBg = saltColors.subBackground,
        inputBg = saltColors.subBackground,
        hoverBg = hover,
        border = border,
        borderSubtle = border.copy(alpha = (border.alpha * 0.6f).coerceAtLeast(0.06f)),
        textPrimary = saltColors.text,
        textSecondary = saltColors.subText,
        textMuted = saltColors.text.copy(alpha = 0.48f),
        accent = highlight,
        accentSoft = highlight.copy(alpha = 0.16f),
        accentBorder = highlight.copy(alpha = 0.38f),
        accentText = highlight,
        success = saltColors.success,
        warn = saltColors.warning,
        error = saltColors.error
    )
}

@Composable
internal fun TimingGhostButton(
    text: String,
    palette: TimingPalette,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        text = text,
        enabled = enabled,
        appearance = if (selected) ButtonAppearance.Filled else ButtonAppearance.Subtle,
        size = ControlSize.Small,
        maxLines = 1
    )
}

@Composable
internal fun TimingSoftAccentButton(
    text: String,
    palette: TimingPalette,
    enabled: Boolean = true,
    primary: Boolean = false,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        text = text,
        enabled = enabled,
        appearance = if (primary) ButtonAppearance.Filled else ButtonAppearance.Subtle,
        size = ControlSize.Small,
        maxLines = 1
    )
}

@Composable
internal fun TimingFilterChip(
    text: String,
    selected: Boolean,
    palette: TimingPalette,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        text = text,
        appearance = if (selected) ButtonAppearance.Filled else ButtonAppearance.Subtle,
        size = ControlSize.Small,
        maxLines = 1
    )
}

@Composable
internal fun TimingSearchField(
    value: String,
    placeholder: String,
    palette: TimingPalette,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var focused by remember { mutableStateOf(false) }
    val shape = SaltTheme.shapes.medium
    val borderColor = if (focused) SaltTheme.colors.highlight.copy(alpha = 0.45f) else SaltTheme.colors.stroke

    Row(
        modifier = modifier
            .clip(shape)
            .background(palette.inputBg)
            .border(width = if (focused) 1.dp else Dp.Hairline, color = borderColor, shape = shape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    color = palette.textMuted,
                    fontSize = 12.sp,
                    fontFamily = palette.fontFamily,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = SaltTheme.textStyles.sub.copy(
                    color = SaltTheme.colors.text,
                    fontSize = 12.sp
                ),
                cursorBrush = SolidColor(if (palette.isDark) Color.White else SaltTheme.colors.highlight),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
            )
        }
        if (value.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            Text(
                text = "清空",
                color = palette.textMuted,
                fontSize = 11.sp,
                fontFamily = palette.fontFamily,
                modifier = Modifier
                    .clip(SaltTheme.shapes.small)
                    .clickable { onValueChange("") }
                    .padding(horizontal = 4.dp, vertical = 1.dp)
            )
        }
    }
}

package com.spw.lyrics.timing

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 兼容 SPW 1.20.0 Compose 运行时的 Path 工厂，避免直接调用 Path() 编译到宿主缺失的 Path_nonAndroidKt。
 */
private val composePathFactory: (() -> Path)? by lazy {
    listOf(
        "androidx.compose.ui.graphics.SkiaBackedPath_skikoKt",
        "androidx.compose.ui.graphics.DesktopPath_desktopKt",
        "androidx.compose.ui.graphics.Path_nonAndroidKt"
    ).firstNotNullOfOrNull { clsName ->
        runCatching {
            val method = Class.forName(clsName).getMethod("Path")
            val factory: () -> Path = { method.invoke(null) as Path }
            factory
        }.getOrNull()
    }
}

internal fun newComposePath(): Path =
    composePathFactory?.invoke() ?: error("Compose Path factory unavailable")

/** SPW Lyrics Timing 主图标：三段逐字律动音轨 + 精密时间游标。 */
@Composable
internal fun LyricsTimingIcon(
    size: Dp = 20.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height

        val gradient = Brush.linearGradient(
            colors = listOf(Color(0xFF0EA5E9), Color(0xFF6366F1), Color(0xFFEC4899)),
            start = Offset(0f, h),
            end = Offset(w, 0f)
        )

        val barH = (h * 0.14f).coerceAtLeast(2.2f)
        val radius = CornerRadius(barH / 2f, barH / 2f)

        // 三段渐进词块
        drawRoundRect(
            brush = gradient,
            topLeft = Offset(w * 0.12f, h * 0.24f),
            size = Size(w * 0.44f, barH),
            cornerRadius = radius
        )
        drawRoundRect(
            brush = gradient,
            topLeft = Offset(w * 0.12f, h * 0.47f),
            size = Size(w * 0.62f, barH),
            cornerRadius = radius
        )
        drawRoundRect(
            brush = gradient,
            topLeft = Offset(w * 0.12f, h * 0.70f),
            size = Size(w * 0.36f, barH),
            cornerRadius = radius
        )

        // 右侧精密时间指针折线
        val strokeW = (w * 0.11f).coerceAtLeast(1.8f)
        val cursorPath = newComposePath().apply {
            moveTo(w * 0.74f, h * 0.16f)
            lineTo(w * 0.74f, h * 0.84f)
            moveTo(w * 0.64f, h * 0.26f)
            lineTo(w * 0.74f, h * 0.16f)
            lineTo(w * 0.84f, h * 0.26f)
        }
        drawPath(
            path = cursorPath,
            brush = gradient,
            style = Stroke(width = strokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

/** Aura 同款六齿圆润轮廓设置齿轮图标。 */
@Composable
internal fun SettingsGearIcon(
    color: Color,
    size: Dp = 16.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val cx = w * 0.5f
        val cy = h * 0.5f
        val stroke = (w * 0.095f).coerceAtLeast(1.4f)

        drawCircle(
            color = color,
            radius = w * 0.145f,
            center = Offset(cx, cy),
            style = Stroke(width = stroke)
        )

        val rOuter = w * 0.43f
        val rInner = w * 0.305f
        val halfToothRad = Math.toRadians(11.5)
        val valleyOffsetRad = Math.toRadians(30.0)

        fun pt(angleRad: Double, r: Float): Offset = Offset(
            cx + kotlin.math.cos(angleRad).toFloat() * r,
            cy + kotlin.math.sin(angleRad).toFloat() * r
        )

        val path = newComposePath().apply {
            for (i in 0 until 6) {
                val base = Math.toRadians(-90.0 + i * 60.0)
                val pStart = pt(base - halfToothRad, rOuter)
                val pPeak = pt(base, rOuter * 1.03f)
                val pEnd = pt(base + halfToothRad, rOuter)
                val pValley = pt(base + valleyOffsetRad, rInner)
                val pShoulderOut = pt(base + halfToothRad + Math.toRadians(6.0), (rOuter + rInner) * 0.5f)
                val nextBase = Math.toRadians(-90.0 + ((i + 1) % 6) * 60.0)
                val pNextStart = pt(nextBase - halfToothRad, rOuter)
                val pShoulderIn = pt(nextBase - halfToothRad - Math.toRadians(6.0), (rOuter + rInner) * 0.5f)

                if (i == 0) {
                    moveTo(pStart.x, pStart.y)
                }
                quadraticTo(pPeak.x, pPeak.y, pEnd.x, pEnd.y)
                quadraticTo(pShoulderOut.x, pShoulderOut.y, pValley.x, pValley.y)
                quadraticTo(pShoulderIn.x, pShoulderIn.y, pNextStart.x, pNextStart.y)
            }
            close()
        }

        drawPath(
            path = path,
            color = color,
            style = Stroke(
                width = stroke,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
    }
}

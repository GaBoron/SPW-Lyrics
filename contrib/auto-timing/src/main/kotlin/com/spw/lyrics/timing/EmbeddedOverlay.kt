package com.spw.lyrics.timing

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.pointerInput

/** 隐藏底层宿主内容并阻断键盘焦点进入（Tab / 方向键不会穿透到不可见的 SPW 页面）。 */
internal fun Modifier.isolateHiddenHostFocus(hidden: Boolean): Modifier =
    if (!hidden) {
        this
    } else {
        this.alpha(0f)
            .focusProperties {
                canFocus = false
                onEnter = { cancelFocusChange() }
            }
            .focusGroup()
    }

/** 将键盘焦点遍历限制在当前浮层内，防止 Tab / 方向键逃逸到底层宿主控件。 */
internal fun Modifier.trapOverlayFocus(): Modifier =
    this.focusProperties {
        onExit = { cancelFocusChange() }
    }.focusGroup()

/** 放在浮层内容之前，吸收空白区域点击事件避免穿透到底层宿主页面。 */
@Composable
internal fun BoxScope.HostInputShield() {
    Box(
        Modifier.matchParentSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent().changes.forEach { it.consume() }
                }
            }
        }
    )
}

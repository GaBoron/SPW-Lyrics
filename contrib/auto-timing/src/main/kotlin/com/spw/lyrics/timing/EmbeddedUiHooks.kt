@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.lyrics.timing

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import java.util.concurrent.atomic.AtomicBoolean

/** SPW 1.20.0 左侧栏「逐字打轴」入口与主画布叠加层 Hook 管理器。 */
internal class EmbeddedUiHooks(
    private val controller: TimingUiController
) {
    private val hookLifetime = HookLifetime()
    private val hostContentHideHookAttempted = AtomicBoolean(false)

    private fun own(handle: HookHandle, update: () -> Unit = {}): Boolean =
        hookLifetime.add({ handle.unhook() }, update)

    enum class InstallState { INACTIVE, PERMISSION_DENIED, HOOK_FAILED, ACTIVE }

    @Volatile
    var installState: InstallState = InstallState.INACTIVE
        private set

    val isEmbeddedActive: Boolean get() = installState == InstallState.ACTIVE

    var sidebarHookInstalled by mutableStateOf(false)
        private set

    var topBarHookInstalled by mutableStateOf(false)
        private set

    fun install() {
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) {
            hookLifetime.commit { installState = InstallState.PERMISSION_DENIED }
            TimingLog.warn("未授予 CLASS_TRANSFORM 权限，内嵌工作台未启用。")
            return
        }

        if (!hookLifetime.commit { installState = InstallState.HOOK_FAILED }) return
        val registrar = WorkshopApi.hookRegistrar

        // 1. 主内容区叠加层 Hook（priority = 100，位于默认优先级插件之下，兼容未发 Navigator 通知的第三方插件）
        val appNavResult = runCatching {
            registrar.afterComposable(
                className = SpwHostSymbols.APP_NAVIGATION_CLASS,
                methodName = SpwHostSymbols.APP_NAVIGATION_METHOD,
                inClass = SpwHostSymbols.NAV_CONTENT_SINGLETON_CLASS,
                priority = 100
            ) {
                EmbeddedTimingHostOverlay(controller, startInsetDp = 0f)
            }
        }

        if (appNavResult.isSuccess) {
            if (!own(appNavResult.getOrThrow()) { installState = InstallState.ACTIVE }) return
        } else {
            TimingLog.warn("AppNavigation Hook 安装失败，回退尝试 NavigationContent", appNavResult.exceptionOrNull())
            val surfaceContentResult = runCatching {
                registrar.afterComposable(
                    className = SpwHostSymbols.NAV_CONTENT_CLASS,
                    methodName = SpwHostSymbols.NAV_CONTENT_METHOD,
                    inClass = SpwHostSymbols.MAIN_SURFACE_CLASS,
                    parameterTypes = listOf(
                        "dev.chrisbanes.haze.HazeState",
                        "androidx.compose.ui.Modifier",
                        "float",
                        "float"
                    ),
                    priority = 50
                ) { call ->
                    val startInsetDp = (call.getArgument(2) as? Number)?.toFloat()?.coerceAtLeast(0f) ?: 0f
                    EmbeddedTimingHostOverlay(controller, startInsetDp)
                }
            }
            surfaceContentResult.onSuccess { handle ->
                if (!own(handle) { installState = InstallState.ACTIVE }) return
            }.onFailure { err ->
                TimingLog.warn("主内容区 Hook 安装失败", err)
                return
            }
        }

        // 2a. 左侧边栏独立入口（在「设置」渲染后追加，与 Aura replaceComposable 及 Echo/统计 完美共存）
        runCatching {
            val routeItemClass = Class.forName(SpwHostSymbols.SIDEBAR_ROUTE_ITEM_CLASS)
            val routeGetter = routeItemClass.getMethod(SpwHostSymbols.SIDEBAR_ROUTE_GETTER)
            val settingsRouteClass = Class.forName(SpwHostSymbols.SETTINGS_ROUTE_CLASS)
            registrar.afterComposable(
                className = SpwHostSymbols.SIDEBAR_CLASS,
                methodName = SpwHostSymbols.SIDEBAR_ROUTE_ITEM_METHOD,
                inClass = SpwHostSymbols.SIDEBAR_ITEMS_CONTENT_CLASS,
                parameterTypes = listOf(SpwHostSymbols.SIDEBAR_ROUTE_ITEM_CLASS),
                priority = 100
            ) { call ->
                val routeItem = call.getArgument(0)
                if (settingsRouteClass.isInstance(routeGetter.invoke(routeItem))) {
                    CompositionLocalProvider(LocalTimingReducedMotion provides controller.reduceMotion) {
                        if (controller.showSidebarEntry) {
                            EmbeddedSidebarEntry(
                                selected = controller.isOpen,
                                onClick = {
                                    ensureHostContentHideHookInstalled()
                                    controller.open()
                                },
                                onHostRouteChanged = { controller.close() }
                            )
                        }
                    }
                }
            }
        }.onSuccess { handle ->
            own(handle) { Snapshot.withMutableSnapshot { sidebarHookInstalled = true } }
            TimingLog.info("左侧边栏「逐字打轴」入口 Hook 安装成功。")
        }.onFailure { err ->
            TimingLog.warn("左侧边栏入口 Hook 安装失败，将使用顶栏入口", err)
        }

        // 2b. 顶栏回退入口
        runCatching {
            registrar.afterComposable(
                className = SpwHostSymbols.DEBUG_CAPTION_BUTTON_CLASS,
                methodName = SpwHostSymbols.DEBUG_CAPTION_BUTTON_METHOD,
                inClass = SpwHostSymbols.CAPTION_BUTTONS_CLASS,
                parameterTypes = emptyList()
            ) {
                CompositionLocalProvider(LocalTimingReducedMotion provides controller.reduceMotion) {
                    if (!controller.showSidebarEntry || !sidebarHookInstalled) {
                        EmbeddedTopBarEntry(
                            onClick = {
                                ensureHostContentHideHookInstalled()
                                controller.open()
                            }
                        )
                    }
                }
            }
        }.onSuccess { handle ->
            own(handle) { Snapshot.withMutableSnapshot { topBarHookInstalled = true } }
        }.onFailure { err ->
            TimingLog.warn("顶部标题栏回退入口 Hook 安装失败", err)
        }

        // 3. 路由联动自动收起（priority = 200）
        listOf(
            "navigate" to listOf(SpwHostSymbols.SCREEN_ROUTE_CLASS),
            "replace" to listOf(SpwHostSymbols.SCREEN_ROUTE_CLASS),
            "back" to emptyList(),
            "forward" to emptyList()
        ).forEach { (navMethod, paramTypes) ->
            runCatching {
                registrar.hookMethod(
                    className = SpwHostSymbols.NAVIGATOR_CLASS,
                    methodName = navMethod,
                    parameterTypes = paramTypes,
                    priority = 200
                ) {
                    before {
                        if (!isSelfNavigationDispatching && controller.isOpen) {
                            controller.close()
                        }
                    }
                }
            }.onSuccess { own(it) }
                .onFailure { err -> TimingLog.warn("Navigator.$navMethod Hook 失败", err) }
        }

        // 4. 侧边栏单选互斥（检查 !bypassSidebarStyleMask）
        runCatching {
            registrar.hookMethod(
                className = SpwHostSymbols.SIDEBAR_ITEM_STYLE_CLASS,
                methodName = SpwHostSymbols.SIDEBAR_STYLE_BG_METHOD,
                parameterTypes = listOf("boolean", "boolean")
            ) {
                before { param ->
                    if (controller.isOpen && !bypassSidebarStyleMask && param.args.size >= 2 && param.args[0] == true) {
                        if (param.args[1] != true) {
                            param.setResult(16L)
                        } else {
                            param.args[0] = false
                        }
                    }
                }
            }
        }.onSuccess { own(it) }

        listOf(
            SpwHostSymbols.SIDEBAR_STYLE_TEXT_COLOR_METHOD,
            SpwHostSymbols.SIDEBAR_STYLE_TEXT_STYLE_METHOD
        ).forEach { methodName ->
            runCatching {
                registrar.hookMethod(
                    className = SpwHostSymbols.SIDEBAR_ITEM_STYLE_CLASS,
                    methodName = methodName,
                    parameterTypes = listOf("boolean")
                ) {
                    before { param ->
                        if (controller.isOpen && !bypassSidebarStyleMask && param.args.isNotEmpty() && param.args[0] == true) {
                            param.args[0] = false
                        }
                    }
                }
            }.onSuccess { own(it) }
        }

        runCatching {
            registrar.hookMethod(
                className = SpwHostSymbols.SIDEBAR_ITEM_STYLE_CLASS,
                methodName = SpwHostSymbols.SIDEBAR_STYLE_INDICATOR_METHOD,
                parameterTypes = emptyList()
            ) {
                before { param ->
                    if (controller.isOpen && !bypassSidebarStyleMask) {
                        param.setResult(false)
                    }
                }
            }
        }.onSuccess { own(it) }
    }

    @OptIn(InternalComposeApi::class)
    fun ensureHostContentHideHookInstalled() {
        if (!isEmbeddedActive || !hostContentHideHookAttempted.compareAndSet(false, true)) return
        if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) return

        runCatching {
            val accessContentMethod = Class.forName(SpwHostSymbols.APP_NAVIGATION_CLASS).getMethod(
                SpwHostSymbols.APP_NAVIGATION_CONTENT_ACCESSOR,
                Composer::class.java,
                Int::class.javaPrimitiveType
            )
            WorkshopApi.hookRegistrar.replaceComposable(
                className = SpwHostSymbols.APP_NAVIGATION_CLASS,
                methodName = SpwHostSymbols.APP_NAVIGATION_CONTENT_ACCESSOR,
                inClass = SpwHostSymbols.APP_NAVIGATION_SINGLETONS_CLASS,
                parameterTypes = emptyList()
            ) {
                Box(Modifier.fillMaxSize().isolateHiddenHostFocus(controller.isOpen)) {
                    accessContentMethod.invoke(null, currentComposer, 0)
                }
            }
        }.onSuccess { handle ->
            own(handle) { Snapshot.withMutableSnapshot { hostContentHideOwner = this@EmbeddedUiHooks } }
            TimingLog.info("主路由内容透明隐藏 Hook 延迟安装成功（已透出 SPW 原生窗口材质/壁纸）。")
        }.onFailure { err ->
            hookLifetime.commit { Snapshot.withMutableSnapshot { if (hostContentHideOwner === this@EmbeddedUiHooks) hostContentHideOwner = null } }
            TimingLog.warn("主路由内容透明隐藏 Hook 安装失败，回退至不透明画布模式", err)
        }
    }

    fun uninstall() {
        hookLifetime.close {
            installState = InstallState.INACTIVE
            Snapshot.withMutableSnapshot {
                sidebarHookInstalled = false
                topBarHookInstalled = false
                if (hostContentHideOwner === this@EmbeddedUiHooks) hostContentHideOwner = null
            }
        }
    }

    companion object {
        @Volatile
        internal var isSelfNavigationDispatching: Boolean = false

        @Volatile
        internal var bypassSidebarStyleMask: Boolean = false

        private var hostContentHideOwner: EmbeddedUiHooks? by mutableStateOf(null)
        internal val isHostContentHiddenHookActive: Boolean get() = hostContentHideOwner != null
    }
}

@Composable
internal fun EmbeddedTimingHostOverlay(controller: TimingUiController, startInsetDp: Float) {
    val focusManager = LocalFocusManager.current
    LaunchedEffect(controller.isOpen, controller.openTriggerSeq) {
        if (controller.isOpen) {
            focusManager.clearFocus(force = true)
        }
    }
    CompositionLocalProvider(LocalTimingReducedMotion provides controller.reduceMotion) {
        HostSidebarSelectionSync(isOpen = controller.isOpen, openTriggerSeq = controller.openTriggerSeq)
        AnimatedVisibility(
            visibleState = timingVisibilityState(controller.isOpen),
            enter = fadeIn(timingTween(180)) + slideInVertically(timingTween(210)) { it / 28 },
            exit = fadeOut(timingTween(140)) + slideOutVertically(timingTween(160)) { it / 40 }
        ) {
            EmbeddedTimingScreen(controller = controller, startInsetDp = startInsetDp)
        }
    }
}

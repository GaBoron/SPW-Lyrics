@file:Suppress("unused")
@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.lyrics.timing

import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

internal fun optionalHostCall(label: String, call: () -> Unit) {
    try {
        call()
    } catch (error: Exception) {
        if (error !is IllegalStateException && error !is UnsupportedOperationException && error !is SecurityException) throw error
        TimingLog.warn("$label（${error.javaClass.simpleName}）")
    } catch (error: LinkageError) {
        TimingLog.warn("$label：宿主接口不兼容（${error.javaClass.simpleName}）")
    }
}

internal fun releasePluginResources(vararg releases: Pair<String, () -> Unit>) {
    val failures = mutableListOf<Throwable>()
    for ((label, release) in releases) {
        try {
            release()
        } catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            TimingLog.warn("$label（${error.javaClass.simpleName}）")
            failures += error
        }
    }
    val failure = failures.firstOrNull { it is Error } ?: failures.firstOrNull() ?: return
    failures.filter { it !== failure }.forEach(failure::addSuppressed)
    throw failure
}

class LyricsTimingPlugin(
    pluginContext: PluginContext
) : SpwPlugin(pluginContext) {
    private var configManager: ConfigManager? = null
    private var configListener: Consumer<ConfigHelper>? = null

    @Synchronized
    override fun start() {
        if (activeController != null) return
        TimingLog.info("SPW Lyrics Timing ${BuildInfo.VERSION} 正在启动")

        val controller = TimingUiController()
        activeController = controller
        PlaybackBridgeRegistry.onPlaybackChanged = { controller.onHostPlaybackChanged() }
        PlaybackBridgeRegistry.onPositionUpdated = { pos -> controller.onHostPositionUpdated(pos) }
        PlaybackBridgeRegistry.onPlayingStateChanged = { playing -> controller.onHostPlayingStateChanged(playing) }

        val hooks = EmbeddedUiHooks(controller)
        hooks.install()
        activeHooks = hooks

        optionalHostCall("注册宿主设置监听失败") {
            val mgr = WorkshopApi.manager.createConfigManager()
            configManager = mgr
            controller.setHostPreferenceWriter { key, value ->
                optionalHostCall("同步写入插件设置失败（$key）") {
                    configManager?.getConfig()?.let { cfg ->
                        cfg.set(key, value)
                        cfg.save()
                    }
                }
            }
            applyHostConfig(controller, mgr.getConfig())
            val listener = Consumer<ConfigHelper> { cfg -> applyHostConfig(controller, cfg) }
            configListener = listener
            mgr.addConfigChangeListener(listener)
        }
        controller.initPersistedStateAsync()

        optionalHostCall("显示启动通知失败") {
            val msg = when (hooks.installState) {
                EmbeddedUiHooks.InstallState.ACTIVE -> "SPW Lyrics Timing 已启用"
                EmbeddedUiHooks.InstallState.PERMISSION_DENIED -> "请授予 SPW Lyrics Timing「修改应用行为与界面」权限并重新启用"
                EmbeddedUiHooks.InstallState.HOOK_FAILED -> "SPW Lyrics Timing 内嵌界面挂载失败，请检查日志"
                EmbeddedUiHooks.InstallState.INACTIVE -> "SPW Lyrics Timing 未启用"
            }
            WorkshopApi.ui.toast(
                msg,
                if (hooks.isEmbeddedActive) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Warning
            )
        }
        TimingLog.info("SPW Lyrics Timing 启动完成：${hooks.installState}")
    }

    @Synchronized
    override fun stop() {
        TimingLog.info("SPW Lyrics Timing 正在停止")
        PlaybackBridgeRegistry.onPlaybackChanged = null
        PlaybackBridgeRegistry.onPositionUpdated = null
        PlaybackBridgeRegistry.onPlayingStateChanged = null
        PlaybackBridgeRegistry.clearPreview()
        val listener = configListener
        val mgr = configManager
        val hooks = activeHooks
        val controller = activeController
        configListener = null
        configManager = null
        activeHooks = null
        activeController = null

        releasePluginResources(
            "解除宿主设置监听失败" to { listener?.let { mgr?.removeConfigChangeListener(it) } },
            "卸载界面 Hook 失败" to { hooks?.uninstall() },
            "释放控制器失败" to { controller?.dispose() }
        )
        TimingLog.info("SPW Lyrics Timing 已停止")
    }

    private fun applyHostConfig(controller: TimingUiController, config: ConfigHelper) {
        val showSidebar = runCatching { config.get("ui.show_sidebar_entry", true) }.getOrDefault(true)
        val reduceMotion = runCatching { config.get("ui.reduce_motion", false) }.getOrDefault(false)
        val exportFormatRaw = runCatching { config.get("export.default_format", "IN_PLACE") }.getOrDefault("IN_PLACE")
        val vocalSep = runCatching { config.get("align.vocal_separation", true) }.getOrDefault(true)
        val globalOffset = runCatching { config.get("align.global_offset", true) }.getOrDefault(true)
        val modelVariant = runCatching { config.get("align.model_variant", "auto") }.getOrDefault("auto")
        val autoSaveHigh = runCatching { config.get("batch.auto_save_high_confidence", false) }.getOrDefault(false)
        controller.updateHostPreferences(
            showSidebar = showSidebar,
            reduceMotionPref = reduceMotion,
            exportFormat = ExportFormatOption.fromPrefValue(exportFormatRaw),
            alignment = AlignmentSettings(
                vocalSeparation = vocalSep,
                globalOffset = globalOffset,
                modelVariant = modelVariant
            ),
            autoSaveHighConf = autoSaveHigh
        )
    }

    companion object {
        @Volatile
        private var activeController: TimingUiController? = null

        @Volatile
        private var activeHooks: EmbeddedUiHooks? = null

        private val exportingLogs = AtomicBoolean(false)

        @JvmStatic
        @JvmName("openWorkbench")
        fun openWorkbench() {
            val hooks = activeHooks
            val controller = activeController
            if (hooks?.isEmbeddedActive == true && controller != null) {
                hooks.ensureHostContentHideHookInstalled()
                controller.open()
            } else {
                optionalHostCall("提示工作台状态失败") {
                    WorkshopApi.ui.toast("SPW Lyrics Timing 内嵌工作台尚未就绪，请检查权限与插件状态", WorkshopApi.Ui.ToastType.Warning)
                }
            }
        }

        @JvmStatic
        @JvmName("exportLogs")
        fun exportLogs() {
            if (!exportingLogs.compareAndSet(false, true)) {
                optionalHostCall("提示日志导出状态失败") {
                    WorkshopApi.ui.toast("正在导出日志，请稍候", WorkshopApi.Ui.ToastType.Warning)
                }
                return
            }
            val worker = Thread({
                try {
                    val result = TimingLog.exportSnapshot()
                    optionalHostCall("显示日志导出通知失败") {
                        WorkshopApi.ui.toast(
                            if (result.revealFailure == null) "日志已导出并在文件管理器中定位"
                            else "日志已导出：${result.file}",
                            if (result.revealFailure == null) WorkshopApi.Ui.ToastType.Success else WorkshopApi.Ui.ToastType.Warning
                        )
                    }
                } catch (err: Exception) {
                    TimingLog.warn("导出日志失败", err)
                    optionalHostCall("显示导出失败通知失败") {
                        WorkshopApi.ui.toast("导出日志失败：${err.javaClass.simpleName}", WorkshopApi.Ui.ToastType.Error)
                    }
                } finally {
                    exportingLogs.set(false)
                }
            }, "spw-lt-log-export").apply { isDaemon = true }
            worker.start()
        }
    }
}

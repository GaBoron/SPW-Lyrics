package dev.gaboron.spwlyrics.localapi

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import java.awt.EventQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

internal data class LocalApiUiState(
    val pluginRunning: Boolean,
    val enabled: Boolean,
    val port: Int,
    val token: String,
    val status: LocalApiStatus,
)

/**
 * Owns Local Lyrics API lifecycle, persistence coordination, and UI state notifications.
 * All socket bind/stop operations execute on a dedicated daemon worker, never on EDT or playback callbacks.
 */
internal class LocalApiService(
    private val store: LocalApiSettingsStore,
    private val stateProvider: LocalApiStateProvider,
    initialEnabled: Boolean,
    private val persistEnabled: (Boolean) -> Unit,
    private val notify: (String) -> Unit,
    private val serverFactory: (LocalApiConfig, LocalApiStateProvider) -> LocalApiServer = { config, provider ->
        LocalApiServer(config, provider)
    },
) : AutoCloseable {
    private val lock = Any()
    private val lifecycle = Executors.newSingleThreadExecutor { task ->
        Thread(task, "spw-lyrics-localapi-lifecycle").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArraySet<(LocalApiUiState) -> Unit>()

    @Volatile private var closed = false
    @Volatile private var enabled = initialEnabled
    @Volatile private var config = store.loadOrInitialize()
    @Volatile private var status: LocalApiStatus = LocalApiStatus.Stopped
    @Volatile private var server: LocalApiServer? = null
    @Volatile private var dialog: LocalApiSettingsDialog? = null
    private var lastNotifiedFailure: Pair<Int, LocalApiStatus.FailureKind>? = null

    fun startIfEnabled() {
        if (enabled && !closed) {
            scheduleReconcile()
        }
    }

    fun uiState(): LocalApiUiState = LocalApiUiState(
        pluginRunning = !closed,
        enabled = enabled,
        port = config.port,
        token = config.token,
        status = status,
    )

    fun addListener(listener: (LocalApiUiState) -> Unit) {
        listeners.add(listener)
        listener(uiState())
    }

    fun removeListener(listener: (LocalApiUiState) -> Unit) {
        listeners.remove(listener)
    }

    /** Called by PluginSettings when spw-lyrics.json changes, or from the settings dialog. */
    fun setEnabled(next: Boolean, persist: Boolean = false) {
        if (closed) return
        val changed = synchronized(lock) {
            val diff = enabled != next
            enabled = next
            diff
        }
        if (persist) {
            runCatching {
                lifecycle.execute {
                    runCatching { persistEnabled(next) }.onFailure {
                        PluginLog.warning("保存本地歌词 API 开关失败", it)
                        notify("无法保存「允许外部应用读取歌词」设置，请检查插件配置权限。")
                    }
                }
            }
        }
        if (changed || next && server == null) {
            scheduleReconcile()
        } else {
            emitState()
        }
    }

    fun applyPort(port: Int): Result<LocalApiConfig> {
        if (closed) return Result.failure(IllegalStateException("插件已停用。"))
        if (!LocalApiAuth.isValidPort(port)) {
            return Result.failure(IllegalArgumentException("端口必须是 $LOCAL_API_MIN_PORT 到 $LOCAL_API_MAX_PORT 之间的整数。"))
        }
        return runCatching {
            val updated = store.savePort(port)
            synchronized(lock) {
                config = updated
                lastNotifiedFailure = null
            }
            if (enabled) scheduleReconcile() else emitState()
            updated
        }
    }

    fun regenerateToken(): Result<LocalApiConfig> {
        if (closed) return Result.failure(IllegalStateException("插件已停用。"))
        return runCatching {
            val updated = store.regenerateToken()
            val activeServer = synchronized(lock) {
                config = updated
                server
            }
            // Rotate in-place and immediately drop all subscribers authenticated with the previous token.
            activeServer?.updateToken(updated.token)
            PluginLog.info("本地歌词 API 令牌已重新生成")
            emitState()
            updated
        }
    }

    fun notifyStateChanged() {
        val activeServer = server ?: return
        if (!closed) activeServer.notifyStateChanged()
    }

    fun openSettings() {
        if (closed) return
        EventQueue.invokeLater {
            if (closed) return@invokeLater
            val active = dialog ?: LocalApiSettingsDialog(
                initialState = uiState(),
                onToggleEnabled = { next -> setEnabled(next, persist = true) },
                onApplyPort = ::applyPort,
                onRegenerateToken = ::regenerateToken,
                subscribe = { listener ->
                    addListener(listener)
                    return@LocalApiSettingsDialog { removeListener(listener) }
                },
            ).also { dialog = it }
            active.show()
        }
    }

    private fun scheduleReconcile() {
        runCatching {
            lifecycle.execute(::reconcile)
        }
    }

    private fun reconcile() {
        val (targetEnabled, targetConfig) = synchronized(lock) {
            if (closed) {
                stopServerLocked()
                return
            }
            enabled to config
        }
        if (!targetEnabled) {
            synchronized(lock) {
                stopServerLocked()
                status = LocalApiStatus.Stopped
                lastNotifiedFailure = null
            }
            PluginLog.info("本地歌词 API 已停止")
            emitState()
            return
        }
        val currentServer = synchronized(lock) { server }
        if (currentServer != null && currentServer.port == targetConfig.port && currentServer.isRunning()) {
            currentServer.updateToken(targetConfig.token, disconnectExisting = false)
            return
        }
        synchronized(lock) { stopServerLocked() }
        val candidate = serverFactory(targetConfig, stateProvider)
        val result = candidate.start()
        val shouldWarn: String?
        synchronized(lock) {
            if (closed || !enabled || config.port != targetConfig.port) {
                runCatching { candidate.close() }
                if (closed || !enabled) {
                    status = LocalApiStatus.Stopped
                    emitState()
                    return
                }
                scheduleReconcile()
                return
            }
            when (result) {
                is LocalApiStatus.Running -> {
                    candidate.updateToken(config.token, disconnectExisting = false)
                    server = candidate
                    status = result
                    lastNotifiedFailure = null
                    shouldWarn = null
                    PluginLog.info("本地歌词 API 已启动 port=${result.port}")
                }
                is LocalApiStatus.Failed -> {
                    runCatching { candidate.close() }
                    server = null
                    status = result
                    val failureKey = result.port to result.kind
                    shouldWarn = if (lastNotifiedFailure != failureKey) {
                        lastNotifiedFailure = failureKey
                        result.message
                    } else null
                    PluginLog.warning("本地歌词 API 启动失败 kind=${result.kind}")
                }
                LocalApiStatus.Stopped -> {
                    runCatching { candidate.close() }
                    server = null
                    status = LocalApiStatus.Stopped
                    shouldWarn = null
                }
            }
        }
        emitState()
        if (shouldWarn != null && !closed) notify(shouldWarn)
    }

    private fun stopServerLocked() {
        val previous = server
        server = null
        if (previous != null) {
            runCatching { previous.close() }.onFailure {
                PluginLog.warning("停止本地歌词 API 异常", it)
            }
        }
    }

    private fun emitState() {
        val snapshot = uiState()
        for (listener in listeners) {
            runCatching { listener(snapshot) }
        }
    }

    override fun close() {
        val activeDialog: LocalApiSettingsDialog?
        synchronized(lock) {
            if (closed) return
            closed = true
            activeDialog = dialog
            dialog = null
            stopServerLocked()
            status = LocalApiStatus.Stopped
        }
        lifecycle.shutdownNow()
        listeners.clear()
        if (activeDialog != null) {
            if (EventQueue.isDispatchThread()) {
                runCatching { activeDialog.close() }
            } else {
                EventQueue.invokeLater { runCatching { activeDialog.close() } }
            }
        }
    }
}

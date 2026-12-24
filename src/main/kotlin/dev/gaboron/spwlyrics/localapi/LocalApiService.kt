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
    val configLoaded: Boolean = true,
    val configError: String? = null,
)

/**
 * Owns Local Lyrics API lifecycle, lazy persistence initialization, and UI state notifications.
 * Construction performs no disk I/O so config failures can never break Lyrics startup or JMX.
 * All socket bind/stop operations execute on a dedicated daemon worker.
 */
internal class LocalApiService(
    private val store: LocalApiSettingsStore,
    private val stateProvider: LocalApiStateProvider,
    initialEnabled: Boolean,
    private val persistEnabled: (Boolean) -> Unit,
    private val notify: (String) -> Unit,
    private val serverFactory: (LocalApiConfig, Long, LocalApiStateProvider) -> LocalApiServer = { config, tokenVersion, provider ->
        LocalApiServer(config, provider, tokenVersion)
    },
) : AutoCloseable {
    private val lock = Any()
    private val storeLock = Any()
    private val lifecycle = Executors.newSingleThreadExecutor { task ->
        Thread(task, "spw-lyrics-localapi-lifecycle").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArraySet<(LocalApiUiState) -> Unit>()

    @Volatile private var closed = false
    @Volatile private var enabled = initialEnabled
    @Volatile private var config: LocalApiConfig? = null
    @Volatile private var tokenVersion = 0L
    @Volatile private var configError: String? = null
    @Volatile private var status: LocalApiStatus = LocalApiStatus.Stopped
    @Volatile private var server: LocalApiServer? = null
    @Volatile private var dialog: LocalApiSettingsDialog? = null
    private var lastNotifiedFailure: Pair<Int, LocalApiStatus.FailureKind>? = null

    fun startIfEnabled() {
        if (enabled && !closed) {
            scheduleReconcile()
        }
    }

    fun uiState(): LocalApiUiState = synchronized(lock) {
        val loaded = config
        LocalApiUiState(
            pluginRunning = !closed,
            enabled = enabled,
            port = loaded?.port ?: LOCAL_API_DEFAULT_PORT,
            token = loaded?.token.orEmpty(),
            status = status,
            configLoaded = loaded != null,
            configError = configError,
        )
    }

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
        if (changed || (next && server == null)) {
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
        return synchronized(storeLock) {
            if (closed) return@synchronized Result.failure(IllegalStateException("插件已停用。"))
            runCatching {
                val updated = store.savePort(port)
                val activeServer: LocalApiServer?
                val nextVersion: Long
                val tokenChanged: Boolean
                synchronized(lock) {
                    val previousToken = config?.token
                    tokenChanged = previousToken != null && previousToken != updated.token
                    if (tokenVersion == 0L || tokenChanged) {
                        tokenVersion++
                    }
                    nextVersion = tokenVersion
                    config = updated
                    configError = null
                    lastNotifiedFailure = null
                    activeServer = server
                }
                if (tokenChanged) {
                    activeServer?.updateToken(updated.token, nextVersion, disconnectExisting = true)
                }
                if (enabled) scheduleReconcile() else emitState()
                updated
            }.onFailure { error ->
                PluginLog.warning("保存本地歌词 API 端口失败", error)
                synchronized(lock) {
                    configError = "无法保存本地歌词 API 配置，请检查数据目录权限。"
                }
                emitState()
            }
        }
    }

    fun regenerateToken(): Result<LocalApiConfig> {
        if (closed) return Result.failure(IllegalStateException("插件已停用。"))
        return synchronized(storeLock) {
            if (closed) return@synchronized Result.failure(IllegalStateException("插件已停用。"))
            runCatching {
                val updated = store.regenerateToken()
                val activeServer: LocalApiServer?
                val nextVersion: Long
                synchronized(lock) {
                    tokenVersion++
                    nextVersion = tokenVersion
                    config = updated
                    configError = null
                    activeServer = server
                }
                // Rotate in-place with a strictly higher version and drop all old-token subscribers.
                activeServer?.updateToken(updated.token, nextVersion, disconnectExisting = true)
                PluginLog.info("本地歌词 API 令牌已重新生成")
                emitState()
                updated
            }.onFailure { error ->
                PluginLog.warning("重新生成本地歌词 API 令牌失败", error)
                synchronized(lock) {
                    configError = "无法保存新访问令牌，请检查数据目录权限。"
                }
                emitState()
            }
        }
    }

    fun notifyStateChanged() {
        val activeServer = server ?: return
        if (!closed) activeServer.notifyStateChanged()
    }

    fun openSettings() {
        if (closed) return
        if (config == null) {
            runCatching {
                lifecycle.execute {
                    if (!closed) {
                        ensureConfigLoaded()
                        emitState()
                    }
                }
            }
        }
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

    private fun ensureConfigLoaded(): Pair<LocalApiConfig, Long>? {
        synchronized(storeLock) {
            val (isClosed, existing) = synchronized(lock) {
                closed to config?.let { it to tokenVersion }
            }
            if (isClosed) return null
            if (existing != null) return existing
            return try {
                val loaded = store.loadOrInitialize()
                synchronized(lock) {
                    if (closed) return null
                    val alreadyLoaded = config
                    if (alreadyLoaded != null) {
                        alreadyLoaded to tokenVersion
                    } else {
                        if (tokenVersion == 0L) tokenVersion = 1L
                        config = loaded
                        configError = null
                        loaded to tokenVersion
                    }
                }
            } catch (error: Throwable) {
                PluginLog.warning("本地歌词 API 配置初始化失败", error)
                synchronized(lock) {
                    if (!closed) {
                        configError = "无法读取或初始化本地歌词 API 配置，请检查数据目录权限。"
                        status = LocalApiStatus.Failed(
                            port = LOCAL_API_DEFAULT_PORT,
                            kind = LocalApiStatus.FailureKind.INTERNAL_ERROR,
                            message = configError.orEmpty(),
                        )
                    }
                }
                null
            }
        }
    }

    private fun reconcile() {
        val targetEnabled = synchronized(lock) {
            if (closed) {
                stopServerLocked()
                return
            }
            enabled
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

        val loaded = ensureConfigLoaded()
        if (loaded == null) {
            val failureMessage = synchronized(lock) {
                stopServerLocked()
                val failure = status as? LocalApiStatus.Failed ?: return
                val key = failure.port to failure.kind
                if (lastNotifiedFailure != key) {
                    lastNotifiedFailure = key
                    failure.message
                } else null
            }
            emitState()
            if (failureMessage != null && !closed) notify(failureMessage)
            return
        }

        val (targetConfig, targetVersion) = loaded
        val currentServer = synchronized(lock) { server }
        if (currentServer != null && currentServer.port == targetConfig.port && currentServer.isRunning()) {
            // Sync only against the latest config/version; monotonic gating rejects stale versions.
            val (latestConfig, latestVersion) = synchronized(lock) {
                (config ?: targetConfig) to tokenVersion
            }
            currentServer.updateToken(latestConfig.token, latestVersion, disconnectExisting = true)
            return
        }

        synchronized(lock) { stopServerLocked() }
        val candidate = serverFactory(targetConfig, targetVersion, stateProvider)
        val result = candidate.start()
        val shouldWarn: String?
        synchronized(lock) {
            if (closed || !enabled || config?.port != targetConfig.port) {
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
                    val latestConfig = config ?: targetConfig
                    val latestVersion = tokenVersion
                    if (latestVersion > targetVersion) {
                        // A rotation occurred while candidate was binding; invalidate anyone connected with the old token.
                        candidate.updateToken(latestConfig.token, latestVersion, disconnectExisting = true)
                    }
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

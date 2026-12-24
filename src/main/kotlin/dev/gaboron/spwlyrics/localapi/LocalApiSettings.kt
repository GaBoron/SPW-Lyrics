package dev.gaboron.spwlyrics.localapi

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import dev.gaboron.spwlyrics.integration.PluginSettings
import java.awt.EventQueue
import kotlin.concurrent.thread

/** Handles opening Local API settings even when the plugin itself is currently stopped. */
internal object LocalApiSettings {
    @Volatile var activeService: LocalApiService? = null

    @OptIn(UnstableSpwWorkshopApi::class)
    fun show() {
        val running = activeService
        if (running != null) {
            running.openSettings()
            return
        }
        thread(isDaemon = true, name = "spw-lyrics-localapi-settings") {
            val store = LocalApiSettingsStore(LocalApiSettingsStore.defaultPath())
            val loaded = runCatching { store.loadOrInitialize() }
            val config = loaded.getOrNull()
            val configError = loaded.exceptionOrNull()?.let { "无法读取或初始化本地歌词 API 配置，请检查数据目录权限。" }
            val configHelper = runCatching {
                WorkshopApi.manager.createConfigManager().getConfig(PluginSettings.CONFIG_FILE)
            }.getOrNull()
            val enabled = runCatching {
                configHelper?.get(PluginSettings.LOCAL_API_ENABLED_KEY, false) == true
            }.getOrDefault(false)
            EventQueue.invokeLater {
                if (activeService != null) {
                    activeService?.openSettings()
                    return@invokeLater
                }
                var current = LocalApiUiState(
                    pluginRunning = false,
                    enabled = enabled,
                    port = config?.port ?: LOCAL_API_DEFAULT_PORT,
                    token = config?.token.orEmpty(),
                    status = LocalApiStatus.Stopped,
                    configLoaded = config != null,
                    configError = configError,
                )
                val listeners = linkedSetOf<(LocalApiUiState) -> Unit>()
                fun publish(next: LocalApiUiState) {
                    current = next
                    listeners.forEach { it(next) }
                }
                LocalApiSettingsDialog(
                    initialState = current,
                    onToggleEnabled = { next ->
                        publish(current.copy(enabled = next))
                        thread(isDaemon = true, name = "spw-lyrics-localapi-save") {
                            runCatching {
                                val helper = checkNotNull(configHelper) { "无法访问插件配置。" }
                                helper.set(PluginSettings.LOCAL_API_ENABLED_KEY, next)
                                helper.save()
                            }
                        }
                    },
                    onApplyPort = { port ->
                        runCatching { store.savePort(port) }.onSuccess { updated ->
                            publish(current.copy(port = updated.port, token = updated.token, configLoaded = true, configError = null))
                        }
                    },
                    onRegenerateToken = {
                        runCatching { store.regenerateToken() }.onSuccess { updated ->
                            publish(current.copy(port = updated.port, token = updated.token, configLoaded = true, configError = null))
                        }
                    },
                    subscribe = { listener ->
                        listeners.add(listener)
                        listener(current)
                        return@LocalApiSettingsDialog { listeners.remove(listener) }
                    },
                ).show()
            }
        }
    }
}

package dev.gaboron.spwlyrics.integration

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import dev.gaboron.spwlyrics.application.AutomaticReplacementPolicy
import dev.gaboron.spwlyrics.diagnostics.LogLevel
import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.diagnostics.PluginPerformance
import dev.gaboron.spwlyrics.domain.LyricsContentMode
import dev.gaboron.spwlyrics.domain.LyricsPreferences
import dev.gaboron.spwlyrics.domain.LyricsSource
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

@OptIn(UnstableSpwWorkshopApi::class)
class PluginSettings(
    private val manager: ConfigManager,
    private val onSelectionChanged: () -> Unit = {},
    private val notify: (String) -> Unit = {},
    private val performance: PluginPerformance = PluginPerformance(),
    private val onContentChanged: () -> Unit = {},
    private val onLogLevel: (LogLevel) -> Unit = {},
    private val onLocalApiEnabledChanged: (Boolean) -> Unit = {},
) : AutoCloseable {
    private val initialConfig = manager.getConfig(CONFIG_FILE)
    private val replacementPolicy = AtomicReference(readPolicy(initialConfig))
    private val selection = AtomicReference(readSelection(initialConfig))
    private val contentMode = AtomicReference(readContentMode(initialConfig))
    private val localApiEnabled = AtomicReference(readLocalApiEnabled(initialConfig))
    private val lock = Any()
    @Volatile private var closed = false
    private var revision = 0L
    private var pending: Future<*>? = null
    private val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "spw-lyrics-config").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val listener = Consumer<ConfigHelper> { config ->
        performance.measure(PluginPerformance.Operation.CONFIG_CALLBACK) {
            synchronized(lock) {
                if (!closed) {
                    val expected = ++revision
                    pending?.cancel(false)
                    pending = worker.schedule({
                        runCatching {
                            performance.measure(PluginPerformance.Operation.CONFIG_RELOAD) { reload(config, expected) }
                        }.onFailure {
                            if (!closed) PluginLog.hostWarning("重新读取歌词设置失败", it)
                        }
                    }, 40, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    private fun reload(config: ConfigHelper, expected: Long) {
        // SPW saves settings through a separate helper; the callback can still hold cached values.
        if (!config.reload()) {
            PluginLog.warning("重新读取配置失败，保留当前设置")
            return
        }
        val nextPolicy = readPolicy(config)
        val nextSelection = readSelection(config)
        val nextContent = readContentMode(config)
        val nextLocalApi = readLocalApiEnabled(config)
        val (selectionChanged, contentChanged, localApiChanged) = synchronized(lock) {
            if (closed || revision != expected) return
            onLogLevel(readLevel(config))
            val policyChanged = replacementPolicy.getAndSet(nextPolicy) != nextPolicy
            val sourcesChanged = selection.getAndSet(nextSelection) != nextSelection
            if (sourcesChanged && nextSelection.enabledSources.none { it.hasLyrics }) {
                PluginLog.warning("所有在线歌词来源均已关闭")
                notify("所有在线歌词来源均已关闭，自动匹配将暂停。")
            }
            Triple(
                sourcesChanged || policyChanged,
                contentMode.getAndSet(nextContent) != nextContent,
                localApiEnabled.getAndSet(nextLocalApi) != nextLocalApi,
            )
        }
        if (!closed && contentChanged) onContentChanged()
        if (!closed && selectionChanged) onSelectionChanged()
        if (!closed && localApiChanged) onLocalApiEnabledChanged(nextLocalApi)
    }

    init {
        onLogLevel(readLevel(initialConfig))
        manager.addConfigChangeListener(CONFIG_FILE, listener)
    }

    fun automaticReplacementPolicy(): AutomaticReplacementPolicy = replacementPolicy.get()
    fun lyricsPreferences(): LyricsPreferences = selection.get()
    fun defaultLyricsContent(): LyricsContentMode = contentMode.get()
    fun localApiEnabled(): Boolean = localApiEnabled.get()

    fun setLocalApiEnabled(enabled: Boolean) {
        val target = manager.getConfig(CONFIG_FILE)
        runCatching { target.reload() }
        synchronized(lock) {
            localApiEnabled.set(enabled)
        }
        target.set(LOCAL_API_ENABLED_KEY, enabled)
        check(target.save()) { "save local_api_enabled failed" }
    }

    private fun readLocalApiEnabled(config: ConfigHelper): Boolean =
        runCatching { config.get(LOCAL_API_ENABLED_KEY, false) }.getOrDefault(false)

    private fun readLevel(config: ConfigHelper) = LogLevel.parse(config.get("log_level", LogLevel.NORMAL.configValue))

    private fun readContentMode(config: ConfigHelper): LyricsContentMode =
        LyricsContentMode.fromConfigValue(config.get("default_lyrics_content", LyricsContentMode.DEFAULT.configValue))

    private fun readSelection(config: ConfigHelper): LyricsPreferences {
        val enabled = LyricsSource.entries
            .filter { it != LyricsSource.LOCAL && config.get(sourceEnabledKey(it), LyricsPreferences.isDefaultEnabled(it)) }
            .toCollection(linkedSetOf())
        return LyricsPreferences(enabledSources = enabled)
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            revision++
            pending?.cancel(true)
        }
        worker.shutdownNow()
        manager.removeConfigChangeListener(listener)
    }

    private fun readPolicy(config: ConfigHelper): AutomaticReplacementPolicy =
        AutomaticReplacementPolicy.fromConfigValue(
            config.get(REPLACEMENT_POLICY_KEY, AutomaticReplacementPolicy.ALWAYS.configValue),
        )

    companion object {
        const val CONFIG_FILE = "spw-lyrics.json"
        const val REPLACEMENT_POLICY_KEY = "automatic_replacement_policy"
        const val LOCAL_API_ENABLED_KEY = "local_api_enabled"

        fun sourceEnabledKey(source: LyricsSource): String = "source_enabled_${source.name.lowercase()}"
    }
}

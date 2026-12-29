package dev.gaboron.spwlyrics.regression

import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import dev.gaboron.spwlyrics.application.LyricsResolver
import dev.gaboron.spwlyrics.diagnostics.LogFiles
import dev.gaboron.spwlyrics.diagnostics.LogLevel
import dev.gaboron.spwlyrics.diagnostics.LogWriter
import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.PluginSettings
import dev.gaboron.spwlyrics.integration.CacheFolderOpener
import dev.gaboron.spwlyrics.localapi.LocalApiSettingsStore
import dev.gaboron.spwlyrics.storage.PluginData
import dev.gaboron.spwlyrics.storage.WindowsLocalData
import dev.gaboron.spwlyrics.provider.LyricsProvider
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
import java.util.zip.ZipFile

@OptIn(UnstableSpwWorkshopApi::class)
internal object PluginLogChecks {
    fun run() {
        val root = Files.createTempDirectory("spw-lyrics-logging")
        try {
            redirectedStorage(root)
            levelsAndExport(root)
            retention(root.resolve("rotation"))
            concurrentWrites(root.resolve("concurrent"))
            val blocked = Files.createFile(root.resolve("blocked"))
            LogWriter(LogFiles(blocked)).use { writer ->
                writer.record(LogLevel.NORMAL, "test")
                check(runCatching { writer.export().get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.cause is IOException)
            }
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private fun redirectedStorage(local: Path) {
        val physical = local.resolve("Packages/测试包/LocalCache/Local")
        val root = PluginData.resolve(local, windows = true) { physical }
        val expected = physical.resolve("SPW Lyrics")
        check(LocalApiSettingsStore.defaultPath(root).parent == expected)
        val opened = mutableListOf<Path>()
        check(CacheFolderOpener(root.resolve("cache"), opened::add).open())
        LogWriter(LogFiles(root)).use { writer ->
            writer.record(LogLevel.NORMAL, "redirected")
            val zip = writer.export().get(5, TimeUnit.SECONDS)
            check(Files.isRegularFile(zip))
            check(CacheFolderOpener(zip.parent, opened::add).open())
        }
        check(opened == listOf(expected.resolve("cache"), expected.resolve("exports")))
        check(opened.all { Files.isDirectory(it) })
        val original = local.resolve("SPW Lyrics")
        check(!Files.exists(original))
        check(PluginData.resolve(local, true) { throw NoClassDefFoundError() } == original)
        check(PluginData.resolve(local, false) { physical } == original)
        if (System.getProperty("os.name").startsWith("Windows")) {
            check(WindowsLocalData.physicalPath().isAbsolute)
            check(PluginData.root == WindowsLocalData.physicalPath().resolve("SPW Lyrics"))
        }
    }

    private fun levelsAndExport(root: Path) {
        val config = TestConfig(root)
        val changes = LinkedBlockingQueue<LogLevel>()
        val writer = LogWriter(LogFiles(root))
        PluginLog.attach(writer)
        try {
            PluginSettings(config, onSelectionChanged = { error("Logging must not restart matching") },
                onLogLevel = { writer.configure(it); changes.add(it) }).use {
                fun switch(value: String, expected: LogLevel) {
                    config.level = value
                    config.listener.accept(config)
                    check(changes.poll(5, TimeUnit.SECONDS) == expected)
                }
                check(changes.remove() == LogLevel.NORMAL)
                PluginLog.info("ordinary")
                PluginLog.detail { error("Should skip evaluating detailed events in normal mode") }
                PluginLog.warning("ordinary-failure", IOException("private-path"))
                switch("detailed", LogLevel.DETAILED)
                PluginLog.detail { "shown-detail" }
                PluginLog.debug { "hidden-debug" }
                switch("debug", LogLevel.DEBUG)
                PluginLog.debug { "shown-debug" }
                val provider = object : LyricsProvider {
                    override val source = LyricsSource.QQ
                    override fun search(query: TrackQuery, keywords: String, limit: Int): List<LyricsCandidate> =
                        throw IOException("private-token $keywords")
                    override fun fetch(candidate: LyricsCandidate) = null
                }
                LyricsResolver(listOf(provider)).use { resolver ->
                    val query = TrackQuery("private-title", listOf("private-artist"), "private-album")
                    check(resolver.searchManual(query, "private-keyword", LyricsSource.QQ).isEmpty())
                }
                switch("invalid", LogLevel.NORMAL)
                PluginLog.debug { "hidden-after-switch" }
                PluginLog.warning("last-error")
                val zip = writer.export().get(5, TimeUnit.SECONDS)
                val text = ZipFile(zip.toFile()).use { archive ->
                    check(archive.size() == 1)
                    archive.getInputStream(archive.entries().nextElement()).bufferedReader().readText()
                }
                check("ordinary" in text && "shown-detail" in text && "shown-debug" in text && "last-error" in text)
                check("QQ" in text && "java.io.IOException" in text)
                check("at " !in text.substringBefore("shown-debug") && ".search:" in text.substringAfter("shown-debug"))
                check("hidden-" !in text && "private-" !in text)
            }
        } finally {
            PluginLog.detach()
            writer.close()
        }
        check(writer.export().isCompletedExceptionally)
    }

    private fun concurrentWrites(root: Path) {
        LogWriter(LogFiles(root)).use { writer ->
            val threads = List(4) { source ->
                Thread {
                    repeat(50) { index -> writer.record(LogLevel.NORMAL, "event-$source-$index") }
                }.apply { start() }
            }
            threads.forEach { it.join() }
            val archive = writer.export().get(10, TimeUnit.SECONDS)
            ZipFile(archive.toFile()).use { zip ->
                val lines = zip.getInputStream(zip.entries().nextElement()).bufferedReader().readLines()
                val events = lines.map { it.substringAfter("[NORMAL] ") }.filter { it.startsWith("event-") }
                check(events.size == 200 && events.toSet().size == 200)
            }
        }
    }

    private fun retention(root: Path) {
        val files = LogFiles(root, maxBytes = 8, maxFiles = 2)
        files.append("first".toByteArray())
        val first = files.prune().single()
        Files.setLastModifiedTime(first, FileTime.from(Instant.now().minus(1, ChronoUnit.DAYS)))
        files.append("second".toByteArray())
        val second = files.prune().first()
        check(second != first)
        files.append("third".toByteArray())
        check(!Files.exists(first) && Files.exists(second))
        val unrelated = Files.writeString(second.resolveSibling("other.log"), "do not export")
        val old = FileTime.from(Instant.now().minus(8, ChronoUnit.DAYS))
        Files.setLastModifiedTime(second, old)
        Files.setLastModifiedTime(unrelated, old)
        val archive = files.export()
        ZipFile(archive.toFile()).use { zip ->
            check(zip.size() == 1)
            check(zip.getInputStream(zip.entries().nextElement()).bufferedReader().readText() == "third")
        }
        check(!Files.exists(second) && Files.exists(unrelated))
        val next = LogFiles(root)
        next.append("new session".toByteArray())
        check(next.prune().size == 2 && Files.exists(archive))
    }

    private class TestConfig(private val root: Path) : ConfigManager, ConfigHelper {
        lateinit var listener: Consumer<ConfigHelper>
        var level: String? = null
        override fun getConfig() = this
        override fun getConfig(fileName: String) = this
        override fun addConfigChangeListener(listener: Consumer<ConfigHelper>) { this.listener = listener }
        override fun addConfigChangeListener(fileName: String, listener: Consumer<ConfigHelper>) { this.listener = listener }
        override fun removeConfigChangeListener(listener: Consumer<ConfigHelper>) = Unit
        override fun getConfigPath() = root.resolve(PluginSettings.CONFIG_FILE)
        override fun reload() = true
        override fun save() = true
        override fun set(key: String, value: Any) = Unit
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: String, defaultValue: T): T =
            if (key == "log_level") (level ?: defaultValue) as T else defaultValue
    }
}

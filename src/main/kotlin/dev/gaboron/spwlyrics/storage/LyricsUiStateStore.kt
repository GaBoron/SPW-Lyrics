package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.domain.AutoTimingOptions
import dev.gaboron.spwlyrics.domain.TimingCommand
import dev.gaboron.spwlyrics.domain.TimingControls
import dev.gaboron.spwlyrics.domain.TimingShortcut
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Properties

/** Remembers choices made in the workspace, independently of plugin configuration and lyric caches. */
internal class LyricsUiStateStore(private val path: Path) {
    private var values = runCatching {
        Properties().apply {
            if (Files.isRegularFile(path)) Files.newBufferedReader(path).use(::load)
        }
    }.getOrElse { Properties() }

    @Synchronized
    fun lyricsFormat(): String = values.getProperty("lyricsFormat", "ttml")

    @Synchronized
    fun candidateSort(): String = values.getProperty("candidateSort", "PREFERENCE")

    @Synchronized
    fun searchSource(): String = values.getProperty("searchSource", "")

    @Synchronized
    fun autoTiming() = AutoTimingOptions(
        language = values.getProperty("timing.language")?.takeIf { it in AutoTimingOptions.languages } ?: "auto",
        separate = values.getProperty("timing.separate", "false").toBoolean(),
        gpu = values.getProperty("timing.gpu", "true").toBoolean(),
        mirrorFirst = values.getProperty("timing.mirrorFirst", "true").toBoolean(),
    )

    @Synchronized
    fun rememberAutoTiming(options: AutoTimingOptions) = write(mapOf(
        "timing.language" to options.language,
        "timing.separate" to options.separate.toString(),
        "timing.gpu" to options.gpu.toString(),
        "timing.mirrorFirst" to options.mirrorFirst.toString(),
    ))

    @Synchronized
    fun timingControls(): TimingControls {
        val step = values.getProperty("timing.seekMs")?.toLongOrNull()?.takeIf { it in TimingControls.steps } ?: 1000
        val showPronunciation = values.getProperty("timing.showPronunciation")?.toBooleanStrictOrNull()
            ?: (values.getProperty("timing.japanese") != "OFF")
        val shortcuts = TimingCommand.entries.mapNotNull { command ->
            val parts = values.getProperty("timing.key.${command.name}")?.split(',') ?: return@mapNotNull null
            if (parts.size != 3) return@mapNotNull null
            val key = TimingShortcut(parts[0].toIntOrNull() ?: return@mapNotNull null,
                parts[1].toBooleanStrictOrNull() ?: return@mapNotNull null,
                parts[2].toBooleanStrictOrNull() ?: return@mapNotNull null)
            if (key.supported) command to key else null
        }.toMap()
        val saved = TimingControls(step, shortcuts, showPronunciation)
        return if (TimingCommand.entries.distinctBy(saved::shortcut).size == TimingCommand.entries.size) saved
        else saved.copy(shortcuts = emptyMap())
    }

    @Synchronized
    fun rememberTimingControls(value: TimingControls): Boolean = write(
        TimingCommand.entries.associate { command ->
            val key = value.shortcuts[command]
            "timing.key.${command.name}" to (key?.let { "${it.code},${it.ctrl},${it.shift}" }.orEmpty())
        } + mapOf("timing.seekMs" to value.stepMs.toString(), "timing.showPronunciation" to value.showPronunciation.toString()),
    )

    @Synchronized
    fun tutorialCompleted(page: String): Boolean = values.getProperty("${page}TutorialCompleted", "false").toBoolean()

    @Synchronized
    fun rememberTutorialCompleted(page: String, value: Boolean): Boolean = write("${page}TutorialCompleted", value.toString())

    @Synchronized
    fun claimSponsorTutorial(page: String): Boolean {
        val first = values.getProperty("sponsorTutorial")?.takeIf { it.isNotBlank() }
        return if (first != null) first == page else write("sponsorTutorial", page)
    }

    @Synchronized
    fun resetTutorials(): Boolean = write(
        listOf("search", "metadata", "batch").associate { "${it}TutorialCompleted" to "false" } +
            ("sponsorTutorial" to ""),
    )

    @Synchronized
    fun rememberLyricsFormat(value: String): Boolean = write("lyricsFormat", value)

    @Synchronized
    fun rememberCandidateSort(value: String): Boolean = write("candidateSort", value)

    @Synchronized
    fun rememberSearchSource(value: String?): Boolean = write("searchSource", value.orEmpty())

    private fun write(key: String, value: String): Boolean = write(mapOf(key to value))

    private fun write(changes: Map<String, String>): Boolean {
        val updated = Properties().apply {
            putAll(this@LyricsUiStateStore.values)
            putAll(changes)
        }
        return runCatching {
            Files.createDirectories(path.parent)
            val pending = path.resolveSibling(path.fileName.toString() + ".pending")
            Files.newBufferedWriter(pending).use { updated.store(it, "Lyrics workspace UI state") }
            try {
                Files.move(pending, path, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(pending, path, REPLACE_EXISTING)
            }
            values = updated
            true
        }.getOrDefault(false)
    }
}

package com.spw.lyrics.timing

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/** 线程安全的轻量滚动日志工具，写入 ~/.spw-lyrics-timing/logs/timing.log。 */
internal object TimingLog {
    private val lock = Any()
    private val onceKeys = ConcurrentHashMap.newKeySet<String>()
    private val timeFmt: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

    private const val MAX_LOG_BYTES = 1024L * 1024L

    fun dataDir(): Path = Path.of(System.getProperty("user.home"), ".spw-lyrics-timing")

    fun logFile(): Path = dataDir().resolve("logs").resolve("timing.log")

    fun info(message: String) = append("INFO", message, null)

    fun warn(message: String, error: Throwable? = null) = append("WARN", message, error)

    fun error(message: String, error: Throwable? = null) = append("ERROR", message, error)

    fun warnOnce(key: String, message: String, error: Throwable? = null) {
        if (onceKeys.add(key)) {
            warn(message, error)
        }
    }

    fun exportSnapshot(): ExportResult {
        val src = logFile()
        val exportDir = dataDir().resolve("logs")
        Files.createDirectories(exportDir)
        val out = exportDir.resolve("timing-export-${System.currentTimeMillis()}.log")
        synchronized(lock) {
            if (Files.isRegularFile(src)) {
                Files.copy(src, out)
            } else {
                Files.writeString(out, "No log entries recorded yet.\n", StandardCharsets.UTF_8)
            }
        }
        val revealError = runCatching {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            if (os.contains("win")) {
                ProcessBuilder("explorer.exe", "/select,${out.toAbsolutePath()}").start()
            } else {
                java.awt.Desktop.getDesktop().open(exportDir.toFile())
            }
        }.exceptionOrNull()
        return ExportResult(out, revealError)
    }

    data class ExportResult(val file: Path, val revealFailure: Throwable?)

    private fun append(level: String, message: String, error: Throwable?) {
        val line = buildString {
            append(timeFmt.format(Instant.now()))
            append(" [").append(level).append("] ")
            append(message)
            if (error != null) {
                append(" (").append(error.javaClass.simpleName)
                val detail = error.message?.take(200)?.replace('\n', ' ')
                if (!detail.isNullOrBlank()) append(": ").append(detail)
                append(')')
            }
            append('\n')
        }
        synchronized(lock) {
            try {
                val file = logFile()
                Files.createDirectories(file.parent)
                if (Files.isRegularFile(file) && Files.size(file) >= MAX_LOG_BYTES) {
                    val rotated = file.resolveSibling("timing.log.1")
                    Files.deleteIfExists(rotated)
                    Files.move(file, rotated)
                }
                Files.writeString(
                    file,
                    line,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND
                )
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            }
        }
    }
}

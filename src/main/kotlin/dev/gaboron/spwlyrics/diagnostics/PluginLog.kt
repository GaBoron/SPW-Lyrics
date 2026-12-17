package dev.gaboron.spwlyrics.diagnostics

import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class LogLevel(val configValue: String) {
    NORMAL("normal"), DETAILED("detailed"), DEBUG("debug");

    companion object {
        fun parse(value: String) = entries.firstOrNull { it.configValue == value } ?: NORMAL
    }
}

/**
 * Plugin-local logging only. Pass fixed event names, enums and counts. Never pass UI text,
 * request data, filenames, track metadata, secrets or exception messages.
 */
internal object PluginLog {
    @Volatile private var writer: LogWriter? = null

    fun attach(target: LogWriter) { writer = target }
    fun detach() { writer = null }

    fun info(event: String) { writer?.record(LogLevel.NORMAL, event) }
    inline fun detail(event: () -> String) {
        val target = writer ?: return
        if (target.enabled(LogLevel.DETAILED)) target.record(LogLevel.DETAILED, event())
    }

    inline fun debug(event: () -> String) {
        val target = writer ?: return
        if (target.enabled(LogLevel.DEBUG)) target.record(LogLevel.DEBUG, event())
    }

    fun warning(event: String, failure: Throwable? = null) {
        writer?.record(LogLevel.NORMAL, "WARN $event", failure)
    }

    fun taskFailure(event: String, failure: Throwable) {
        if (failure is InterruptedException || failure is java.util.concurrent.CancellationException ||
            Thread.currentThread().isInterrupted) return
        warning(event, failure)
    }

    /** Preserve existing host warnings even when the plugin data directory is unavailable. */
    fun hostWarning(event: String, failure: Throwable? = null) {
        warning(event, failure)
        System.getLogger("SPW Lyrics").log(System.Logger.Level.WARNING, event, failure)
    }
}

/** Serialize rotation, writes and export so an immediate export includes the preceding error. */
internal class LogWriter(private val files: LogFiles) : AutoCloseable {
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2048)) { task ->
        Thread(task, "spw-lyrics-log").apply { isDaemon = true }
    }
    private val dropped = AtomicInteger()
    private var unavailable = false
    @Volatile private var level = LogLevel.NORMAL

    fun enabled(required: LogLevel): Boolean = required <= level

    fun configure(value: LogLevel) {
        if (value == level) return
        level = value
        record(LogLevel.NORMAL, "日志档位 $value")
    }

    fun record(required: LogLevel, event: String, failure: Throwable? = null) {
        val active = level
        if (required > active) return
        // Reserve space for errors during bursts of simultaneous provider callbacks.
        if (required != LogLevel.NORMAL && worker.queue.remainingCapacity() < 128) {
            dropped.incrementAndGet()
            return
        }
        val time = Instant.now()
        val accepted = submit {
            val skipped = dropped.getAndSet(0)
            val line = buildString {
                if (skipped > 0) appendLine("$time WARN 日志队列繁忙，跳过 $skipped 条")
                append("$time [$required] $event")
                if (failure != null) appendFailure(failure, active)
                appendLine()
            }
            files.append(line.toByteArray())
        }
        if (!accepted) dropped.incrementAndGet()
    }

    private fun StringBuilder.appendFailure(failure: Throwable, active: LogLevel) {
        generateSequence(failure) { it.cause }.take(5).forEach { cause ->
            append(" <${cause.javaClass.name}>")
            if (active == LogLevel.DEBUG) {
                cause.stackTrace.take(18).forEach { frame ->
                    append("\n    at ${frame.className}.${frame.methodName}:${frame.lineNumber}")
                }
            }
        }
    }

    fun prune() { submit { files.prune() } }

    fun export(): CompletableFuture<Path> {
        val result = CompletableFuture<Path>()
        val accepted = submit {
            runCatching {
                files.append("${Instant.now()} [NORMAL] 导出日志 level=$level\n".toByteArray())
                files.export()
            }.fold(result::complete, result::completeExceptionally)
        }
        if (!accepted) result.completeExceptionally(RejectedExecutionException())
        return result
    }

    private fun submit(action: () -> Unit): Boolean = try {
        worker.execute {
            try {
                action()
                unavailable = false
            } catch (failure: Exception) {
                if (!unavailable) System.getLogger("SPW Lyrics").log(System.Logger.Level.WARNING,
                    "本地日志操作失败：${failure.javaClass.simpleName}")
                unavailable = true
            }
        }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    override fun close() {
        worker.shutdown()
        try {
            worker.awaitTermination(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

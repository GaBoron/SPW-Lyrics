package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.telemetry.TelemetryAiBackend
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A cancelled operation may only stop its own connection/process, never its successor. */
internal class GenerationJob(
    val preferGpu: Boolean = true,
    val reportDevice: (String) -> Unit = {},
) {
    @Volatile private var cancelled = false
    @Volatile var lastBackend: TelemetryAiBackend = TelemetryAiBackend.UNKNOWN
        private set
    @Volatile private var usedDml = false
    @Volatile private var usedCpu = false
    private val stop = AtomicReference<(() -> Unit)?>(null)

    fun noteBackend(backend: TelemetryAiBackend) {
        lastBackend = backend
        when (backend) {
            TelemetryAiBackend.DML -> usedDml = true
            TelemetryAiBackend.CPU -> usedCpu = true
            TelemetryAiBackend.UNKNOWN -> Unit
        }
    }

    fun effectiveBackend(): TelemetryAiBackend = when {
        usedCpu -> TelemetryAiBackend.CPU
        usedDml -> TelemetryAiBackend.DML
        else -> TelemetryAiBackend.UNKNOWN
    }

    fun cancel() {
        cancelled = true
        stop.getAndSet(null)?.let { action -> Thread.startVirtualThread { runCatching(action) } }
    }

    fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) throw CancellationException("已取消生成。")
    }

    fun <T> withCancellation(cancel: () -> Unit, block: () -> T): T {
        stop.set(cancel)
        try {
            checkActive()
            return block()
        } finally {
            stop.set(null)
        }
    }

    fun <T> runProcess(builder: ProcessBuilder, action: (Process) -> T): T {
        checkActive()
        val child = builder.start()
        fun terminate() {
            child.descendants().use { stream -> stream.forEach { it.destroyForcibly() } }
            child.destroyForcibly()
        }
        try {
            return withCancellation(::terminate) {
                val result = action(child)
                check(child.waitFor(30, TimeUnit.SECONDS)) { "本地引擎未能正常退出。" }
                checkActive()
                check(child.exitValue() == 0) { "本地引擎异常退出（${child.exitValue()}）。" }
                result
            }
        } finally {
            if (child.isAlive) terminate()
        }
    }
}

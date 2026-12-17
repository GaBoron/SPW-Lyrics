package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Records cancellation even while the worker is starting the executable. */
internal class AnalysisProcess {
    private val stopping = AtomicBoolean()
    private val child = AtomicReference<Process?>()
    val stopped: Boolean get() = stopping.get()

    fun attach(process: Process) {
        child.set(process)
        if (stopped) stopChild()
    }

    fun stop() {
        stopping.set(true)
        stopChild()
    }

    private fun stopChild() {
        val process = child.getAndSet(null) ?: return
        if (!process.isAlive) return
        // Neither page cancellation nor plugin stop waits for an unresponsive child.
        Thread.ofVirtual().name("spw-lyrics-process-stop").start {
            runCatching { process.destroyForcibly() }.onFailure {
                PluginLog.hostWarning("终止音频分析进程失败", it)
            }
        }
    }
}

package dev.gaboron.spwlyrics.application

import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Runs independent provider work concurrently under one caller-owned deadline. */
internal class ProviderTaskPool(
    private val parallelism: Int = DEFAULT_PARALLELISM,
) : AutoCloseable {
    private val executor = ThreadPoolExecutor(parallelism, parallelism, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "spw-provider-${THREAD_NUMBER.incrementAndGet()}").apply { isDaemon = true }
    }

    fun <T> collect(
        tasks: List<() -> T?>,
        deadlineNanos: Long,
        stopWhen: (completed: List<IndexedValue<T>>, pendingIndices: Set<Int>) -> Boolean = { _, _ -> false },
        onProgress: (completed: List<IndexedValue<T>>, pendingIndices: Set<Int>) -> Unit = { _, _ -> },
    ): List<IndexedValue<T>> {
        if (tasks.isEmpty()) return emptyList()
        val completion = LinkedBlockingQueue<FutureTask<TaskOutcome<T>>>()
        val futures = submit(tasks, completion)
        val completed = mutableListOf<IndexedValue<T>>()
        val pending = tasks.indices.toMutableSet()
        try {
            while (pending.isNotEmpty()) {
                val remaining = remainingNanos(deadlineNanos)
                if (remaining <= 0L) break
                val future = if (deadlineNanos == Long.MAX_VALUE) {
                    completion.take()
                } else {
                    completion.poll(remaining, TimeUnit.NANOSECONDS) ?: break
                }
                val outcome = runCatching { future.get() }.getOrNull() ?: continue
                pending -= outcome.index
                outcome.value?.let { completed += IndexedValue(outcome.index, it) }
                onProgress(completed.sortedBy(IndexedValue<T>::index), pending.toSet())
                if (stopWhen(completed, pending)) break
            }
        } finally {
            futures.filterNot { it.isDone }.forEach { it.cancel(true) }
        }
        return completed.sortedBy(IndexedValue<T>::index)
    }

    /** Interim values and completion share a queue, so only the caller invokes playback callbacks. */
    fun <T : Any> collectProgressively(
        tasks: List<((T) -> Unit) -> Unit>,
        snapshotDeadlineNanos: Long,
        completionDeadlineNanos: Long,
        stopWhen: (completed: List<IndexedValue<T>>, pendingIndices: Set<Int>) -> Boolean,
        onProgress: (completed: List<IndexedValue<T>>, pendingIndices: Set<Int>) -> Unit,
        onSnapshot: (List<IndexedValue<T>>) -> Unit,
    ): List<IndexedValue<T>> {
        val events = LinkedBlockingQueue<TaskOutcome<T>>()
        val futures = mutableListOf<FutureTask<Unit>>()
        val completed = mutableListOf<IndexedValue<T>>()
        val pending = tasks.indices.toMutableSet()
        var next = 0
        var active = 0
        var firstSnapshot = false
        try {
            while (pending.isNotEmpty()) {
                while (active < parallelism && next < tasks.size) {
                    val index = next++
                    val task = FutureTask({
                        try {
                            tasks[index] { value -> events.add(TaskOutcome(index, value)) }
                        } finally {
                            events.add(TaskOutcome(index, null))
                        }
                    }, Unit)
                    futures += task
                    executor.execute(task)
                    active++
                }
                val deadline = if (firstSnapshot) completionDeadlineNanos
                    else minOf(snapshotDeadlineNanos, completionDeadlineNanos)
                val event = events.poll(remainingNanos(deadline).coerceAtLeast(0L), TimeUnit.NANOSECONDS)
                if (event == null) {
                    if (firstSnapshot || remainingNanos(completionDeadlineNanos) <= 0) break
                    firstSnapshot = true
                    onSnapshot(emptyList())
                    continue
                }
                if (event.value == null) {
                    pending -= event.index
                    active--
                } else {
                    completed += IndexedValue(event.index, event.value)
                    firstSnapshot = true
                    onSnapshot(completed.toList())
                }
                onProgress(completed.toList(), pending.toSet())
                // A provider with further alternatives must finish before it can trigger early stop.
                if (event.value == null && stopWhen(completed, pending)) break
            }
        } finally {
            futures.filterNot { it.isDone }.forEach {
                it.cancel(true)
                executor.remove(it)
            }
        }
        return completed.sortedBy { it.index }
    }

    override fun close() {
        executor.shutdownNow()
    }

    /** Queue the cancellable task itself, so obsolete providers leave the executor immediately. */
    private fun <T> submit(
        tasks: List<() -> T?>,
        completion: LinkedBlockingQueue<FutureTask<TaskOutcome<T>>>,
    ): List<FutureTask<TaskOutcome<T>>> {
        val submitted = mutableListOf<FutureTask<TaskOutcome<T>>>()
        try {
            tasks.forEachIndexed { index, action ->
                submitted += submitOne(index, action, completion)
            }
            return submitted
        } catch (error: RuntimeException) {
            submitted.forEach { it.cancel(true) }
            throw error
        }
    }

    private fun <T> submitOne(
        index: Int,
        action: () -> T?,
        completion: LinkedBlockingQueue<FutureTask<TaskOutcome<T>>>,
    ): FutureTask<TaskOutcome<T>> {
        val task = object : FutureTask<TaskOutcome<T>>({ TaskOutcome(index, runCatching(action).getOrNull()) }) {
            override fun done() {
                if (isCancelled) executor.remove(this)
                completion.add(this)
            }
        }
        executor.execute(task)
        return task
    }

    private fun remainingNanos(deadlineNanos: Long): Long =
        if (deadlineNanos == Long.MAX_VALUE) Long.MAX_VALUE else deadlineNanos - System.nanoTime()

    private data class TaskOutcome<T>(val index: Int, val value: T?)

    private companion object {
        const val DEFAULT_PARALLELISM = 15
        val THREAD_NUMBER = AtomicInteger()
    }
}

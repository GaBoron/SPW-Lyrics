package com.spw.lyrics.timing

/** 锁内登记 Hook 所有权，锁外逆序解除；宿主卸载可能先于注册完成。 */
internal class HookLifetime {
    private val lock = Any()
    private var closed = false
    private val releases = mutableListOf<() -> Unit>()

    fun commit(update: () -> Unit): Boolean = synchronized(lock) {
        if (closed) {
            false
        } else {
            update()
            true
        }
    }

    fun add(release: () -> Unit, update: () -> Unit = {}): Boolean {
        val accepted = commit {
            releases.add(release)
            update()
        }
        if (!accepted) release()
        return accepted
    }

    fun close(update: () -> Unit = {}) {
        val owned = synchronized(lock) {
            if (closed) return
            closed = true
            update()
            releases.toList().also { releases.clear() }
        }
        var failure: Throwable? = null
        owned.asReversed().forEach { release ->
            try {
                release()
            } catch (error: Throwable) {
                if (error is Error && failure !is Error) failure = error
                else if (failure == null) failure = error
                TimingLog.warn("解除 Hook 失败（${error.javaClass.simpleName}）")
            }
        }
        failure?.let { throw it }
    }
}

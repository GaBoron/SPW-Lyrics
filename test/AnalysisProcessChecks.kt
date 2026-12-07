package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.integration.AnalysisProcess
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal object AnalysisProcessChecks {
    fun run() {
        val cancelledBeforeLaunch = AnalysisProcess()
        cancelledBeforeLaunch.stop()
        val lateChild = Child()
        cancelledBeforeLaunch.attach(lateChild)
        cancelledBeforeLaunch.stop()
        lateChild.checkStoppedOnce()

        val cancelledAfterLaunch = AnalysisProcess()
        val startedChild = Child()
        cancelledAfterLaunch.attach(startedChild)
        check(startedChild.stopCount.get() == 0)
        cancelledAfterLaunch.stop()
        cancelledAfterLaunch.stop()
        startedChild.checkStoppedOnce()
    }

    private class Child : Process() {
        val stopCount = AtomicInteger()
        private val terminated = CountDownLatch(1)

        override fun isAlive() = true
        override fun destroyForcibly(): Process {
            stopCount.incrementAndGet()
            terminated.countDown()
            return this
        }

        fun checkStoppedOnce() {
            check(terminated.await(5, TimeUnit.SECONDS)) { "Cancelled analysis left its child running" }
            check(stopCount.get() == 1)
        }

        override fun getOutputStream(): OutputStream = error("Unused")
        override fun getInputStream(): InputStream = error("Unused")
        override fun getErrorStream(): InputStream = error("Unused")
        override fun waitFor(): Int = error("Cancellation must not wait for process exit")
        override fun exitValue(): Int = error("Unused")
        override fun destroy() = error("Expected forced termination")
    }
}

package dev.gaboron.spwlyrics.integration.generationengine

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

internal class ModelDownload(
    private val url: URL,
    private val label: String,
    private val size: Long,
    private val job: GenerationJob,
    private val progress: (String) -> Unit,
) {
    fun save(path: Path) {
        progress("正在连接 ${url.host} · $label…")
        val plan = when {
            size < 8L * 1024 * 1024 -> listOf(1)
            size < 32L * 1024 * 1024 -> listOf(4, 1)
            else -> listOf(64, 16, 4, 1)
        }
        for (index in plan.indices) {
            val parts = plan[index]
            try {
                transfer(path, parts)
                return
            } catch (failure: ExecutionException) {
                job.checkActive()
                if (failure.cause !is IOException || index == plan.lastIndex) throw failure
                val next = plan[index + 1]
                progress("${parts} 路下载失败，正在切换到 ${next} 路…")
            }
        }
    }

    private fun transfer(path: Path, parts: Int) {
        val ranges = List(parts) { size * it / parts until size * (it + 1) / parts }
        val connections = ConcurrentHashMap.newKeySet<HttpsURLConnection>()
        fun disconnect() = connections.forEach { it.disconnect() }
        val meter = Meter(parts)
        job.withCancellation(::disconnect) {
            FileChannel.open(path, WRITE, TRUNCATE_EXISTING).use { file ->
                Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                    val completed = ExecutorCompletionService<Unit>(executor)
                    try {
                        ranges.forEach { range ->
                            completed.submit { fetch(range, file, meter, connections) }
                        }
                        repeat(parts) { completed.take().get() }
                    } finally {
                        executor.shutdownNow()
                        disconnect()
                    }
                }
            }
        }
    }

    private fun fetch(
        range: LongRange,
        file: FileChannel,
        meter: Meter,
        connections: MutableSet<HttpsURLConnection>,
    ) {
        var offset = range.first
        val bytes = ByteArray(128 * 1024)
        for (attempt in 0..2) {
            job.checkActive()
            val connection = url.openConnection() as HttpsURLConnection
            connections.add(connection)
            try {
                job.checkActive()
                connection.connectTimeout = 20_000
                connection.readTimeout = 45_000
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (meter.parts > 1) connection.setRequestProperty("Range", "bytes=$offset-${range.last}")
                val status = connection.responseCode
                if (meter.parts > 1) {
                    val expected = "bytes $offset-${range.last}/$size"
                    if (status != 206 || connection.getHeaderField("Content-Range") != expected) {
                        throw IOException("下载源未返回请求的分段（HTTP $status）。")
                    }
                } else if (status != 200) {
                    throw IOException("$label 下载失败（HTTP $status）。")
                }

                connection.inputStream.use { input ->
                    while (offset <= range.last) {
                        job.checkActive()
                        val count = input.read(bytes)
                        if (count < 0) throw EOFException("下载分段不完整。")
                        if (offset + count > range.last + 1) throw IOException("下载分段过长。")
                        val buffer = ByteBuffer.wrap(bytes, 0, count)
                        while (buffer.hasRemaining()) offset += file.write(buffer, offset)
                        meter.add(count)
                    }
                }
                return
            } catch (failure: IOException) {
                job.checkActive()
                val transient = failure is SocketException || failure is SocketTimeoutException ||
                    failure is SSLException || failure is EOFException
                if (!transient || attempt == 2 || meter.parts == 1 || offset > range.last) throw failure
            } finally {
                connections.remove(connection)
                connection.disconnect()
            }
            Thread.sleep(300L * (attempt + 1))
        }
    }

    private inner class Meter(val parts: Int) {
        private var received = 0L
        private var lastBytes = 0L
        private var lastTick = System.nanoTime()

        @Synchronized fun add(count: Int) {
            received += count
            val now = System.nanoTime()
            val elapsed = now - lastTick
            if (elapsed < 250_000_000 && received != size) return
            val rate = (received - lastBytes) * 1e9 / elapsed.coerceAtLeast(1)
            progress("${url.host} · $label · ${parts} 路 · ${received * 100 / size}% · " +
                "${byteSize(received)} / ${byteSize(size)} · ${byteSize(rate.toLong())}/s")
            lastTick = now
            lastBytes = received
        }
    }
}

package dev.gaboron.spwlyrics.integration.generationengine

import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.HexFormat
import javax.net.ssl.HttpsURLConnection

/** Pin both revision and digest. Inference has no downloader and cannot silently switch models. */
internal enum class GenerationModel(
    val label: String,
    val nameOnDisk: String,
    private val source: String,
    val size: Long,
    private val sha256: String,
) {
    VOCAB(
        "词表", "vocab.json",
        "onnx-community/mms-300m-1130-forced-aligner-ONNX/resolve/2100fb247d8e43962eef24491597fbeb8b469531/vocab.json",
        351, "0ff83fc9d044537f7c72d92db15b04917f1e50cada799957963bca61e4305971",
    ),
    ALIGNMENT(
        "逐字对齐模型", "model_int8.onnx",
        "onnx-community/mms-300m-1130-forced-aligner-ONNX/resolve/2100fb247d8e43962eef24491597fbeb8b469531/onnx/model_int8.onnx",
        317341664, "2eb5c3d2f6db2ef476aa7a7e1e5800145973e9064eb5292b1b9b8ada1207712a",
    ),
    VOCALS(
        "人声分离模型", "Kim_Vocal_2.onnx",
        "Derur/UVR-models/resolve/f3bb9a312519f4404dde996ef1054ec30353c46f/Kim_Vocal_2.onnx",
        66759214, "ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b",
    );

    fun installedAt(directory: Path): Boolean {
        val file = directory.resolve(nameOnDisk)
        return Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == size
    }

    fun verify(directory: Path, job: GenerationJob): Boolean {
        if (!installedAt(directory)) return false
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(directory.resolve(nameOnDisk)).buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                job.checkActive()
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
            }
        }
        return HexFormat.of().formatHex(digest.digest()) == sha256
    }

    fun install(directory: Path, job: GenerationJob, mirrorFirst: Boolean, progress: (String) -> Unit) {
        if (verify(directory, job)) return
        Files.createDirectories(directory)
        val hosts = listOf("hf-mirror.net", "huggingface.co")
        val ordered = if (mirrorFirst) hosts else hosts.reversed()
        try {
            download(directory, job, ordered.first(), progress)
        } catch (failure: Exception) {
            job.checkActive()
            progress("$label 下载失败，正在切换下载源…")
            try {
                download(directory, job, ordered.last(), progress)
            } catch (fallback: Exception) {
                job.checkActive()
                throw IllegalStateException("$label 下载失败：${failure.message} / ${fallback.message}", fallback)
            }
        }
    }

    private fun download(directory: Path, job: GenerationJob, host: String, progress: (String) -> Unit) {
        val destination = directory.resolve(nameOnDisk)
        val pending = Files.createTempFile(directory, "model-", ".pending")
        val connection = URI("https://$host/$source").toURL().openConnection() as HttpsURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 45_000
        try {
            job.withCancellation(connection::disconnect) {
                progress("正在连接 $host · $label…")
                check(connection.responseCode == 200) { "$label 下载失败（HTTP ${connection.responseCode}）。" }
                val digest = MessageDigest.getInstance("SHA-256")
                var received = 0L
                var lastBytes = 0L
                var lastTick = System.nanoTime()
                connection.inputStream.use { input ->
                    Files.newOutputStream(pending).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            job.checkActive()
                            val count = input.read(buffer)
                            if (count == -1) break
                            received += count
                            check(received <= size) { "$label 大小异常。" }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            val now = System.nanoTime()
                            val elapsed = now - lastTick
                            if (elapsed >= 250_000_000 || received == size) {
                                val rate = (received - lastBytes) * 1e9 / elapsed.coerceAtLeast(1)
                                progress("$host · $label · ${received * 100 / size}% · " +
                                    "${byteSize(received)} / ${byteSize(size)} · ${byteSize(rate.toLong())}/s")
                                lastTick = now
                                lastBytes = received
                            }
                        }
                    }
                }
                check(received == size && HexFormat.of().formatHex(digest.digest()) == sha256) {
                    "$label 校验失败，请重新准备。"
                }
                job.checkActive()
                Files.move(pending, destination, ATOMIC_MOVE, REPLACE_EXISTING)
            }
        } finally {
            connection.disconnect()
            Files.deleteIfExists(pending)
        }
    }
}

internal fun byteSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1048576 -> "%.1f KiB".format(bytes / 1024.0)
    else -> "%.1f MiB".format(bytes / 1048576.0)
}

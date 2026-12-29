package dev.gaboron.spwlyrics.integration.generationengine

import ai.onnxruntime.OrtEnvironment
import java.io.EOFException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

internal data class RuntimeBinary(
    val archiveEntry: String,
    val fileName: String,
    val size: Long,
    val sha256: String,
)

private enum class RuntimeArchiveFormat { ZIP, TAR_GZ }

/**
 * Platform-specific native ONNX Runtime downloaded on demand for auto-timing.
 * Each entry pins both archive and extracted binary digests alongside the bundled 1.24.3 JNI glue.
 */
internal enum class GenerationRuntime(
    val id: String,
    override val label: String,
    private val archiveFormat: RuntimeArchiveFormat,
    override val size: Long,
    private val archiveSha256: String,
    val binaries: List<RuntimeBinary>,
    private val jniResource: String,
    val jniFileName: String,
    private val jniSize: Long,
    private val jniSha256: String,
) : GenerationAsset {
    WINDOWS_X64(
        id = "win-x64-directml-1.24.4-ort-1.24.3",
        label = "ONNX Runtime（Windows x64 DirectML）",
        archiveFormat = RuntimeArchiveFormat.ZIP,
        size = 12_458_649L,
        archiveSha256 = "57e9f11b73437bef7a309496135d4c1f96b1a8e9ddba60013fa27bfc1d788681",
        binaries = listOf(
            RuntimeBinary(
                archiveEntry = "runtimes/win-x64/native/onnxruntime.dll",
                fileName = "onnxruntime.dll",
                size = 17_328_152L,
                sha256 = "e7eedec6a6f26dc39dc948276a75ef6d2bee3fff944d874ceed0bbd3b97bff40",
            ),
            RuntimeBinary(
                archiveEntry = "runtimes/win-x64/native/onnxruntime_providers_shared.dll",
                fileName = "onnxruntime_providers_shared.dll",
                size = 22_040L,
                sha256 = "265c8daf29637cb259cac8be9f08f2cd45f3883f0f0e4949cbfddd5b4cbec3b6",
            ),
        ),
        jniResource = "/ai/onnxruntime/native/win-x64/onnxruntime4j_jni.dll",
        jniFileName = "onnxruntime4j_jni.dll",
        jniSize = 92_704L,
        jniSha256 = "22c101a9c74c5baa0e74ca33150980799f1a76d267ea77a996655c2b1f680b02",
    ),
    LINUX_X64(
        id = "linux-x64-cpu-1.24.3",
        label = "ONNX Runtime（Linux x64 CPU）",
        archiveFormat = RuntimeArchiveFormat.TAR_GZ,
        size = 8_150_413L,
        archiveSha256 = "4c436a280d650f8bf32c921a2bf4de7c42cc32884c51c90e47de991708bbb5a4",
        binaries = listOf(
            RuntimeBinary(
                archiveEntry = "onnxruntime-linux-x64-1.24.3/lib/libonnxruntime.so.1.24.3",
                fileName = "libonnxruntime.so",
                size = 22_146_944L,
                sha256 = "bc33abfd6154771fe4cb4268d8a8323ce86ab5ee3e110f87f36d26eb1126079c",
            ),
        ),
        jniResource = "/ai/onnxruntime/native/linux-x64/libonnxruntime4j_jni.so",
        jniFileName = "libonnxruntime4j_jni.so",
        jniSize = 88_352L,
        jniSha256 = "0a23ec69a8714fcdf6074fe8251f872639862e02386b6add668ccf87981c8b81",
    );

    fun directory(runtimeRoot: Path): Path = runtimeRoot.resolve(id)

    fun installedAt(runtimeRoot: Path): Boolean {
        val dir = directory(runtimeRoot)
        return binaries.all { binary ->
            val file = dir.resolve(binary.fileName)
            Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) == binary.size
        }
    }

    fun verify(runtimeRoot: Path, job: GenerationJob): Boolean {
        val dir = directory(runtimeRoot)
        return binaries.all { binary ->
            val file = dir.resolve(binary.fileName)
            Files.isRegularFile(file, NOFOLLOW_LINKS) &&
                Files.size(file) == binary.size &&
                verifyFile(file, job, binary.sha256)
        }
    }

    fun install(runtimeRoot: Path, job: GenerationJob, mirrorFirst: Boolean, progress: (String) -> Unit) {
        val dir = directory(runtimeRoot)
        if (verify(runtimeRoot, job)) {
            ensureJni(dir, job)
            return
        }
        Files.createDirectories(dir)
        val urls = downloadUrls(mirrorFirst)
        try {
            downloadAndExtract(dir, job, urls.first(), progress)
        } catch (failure: Exception) {
            job.checkActive()
            progress("$label 下载失败，正在切换下载源…")
            try {
                downloadAndExtract(dir, job, urls.last(), progress)
            } catch (fallback: Exception) {
                job.checkActive()
                throw IllegalStateException("$label 下载失败：${failure.message} / ${fallback.message}", fallback)
            }
        }
    }

    fun prepareNativeDirectory(runtimeRoot: Path, job: GenerationJob): Path {
        val dir = directory(runtimeRoot).toAbsolutePath().normalize()
        check(verify(runtimeRoot, job)) { "$label 缺失或校验失败，请重新准备本地引擎。" }
        ensureJni(dir, job)
        return dir
    }

    internal fun downloadUrls(mirrorFirst: Boolean): List<String> = when (this) {
        WINDOWS_X64 -> listOf(
            "https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime.directml/1.24.4/microsoft.ml.onnxruntime.directml.1.24.4.nupkg",
            "https://globalcdn.nuget.org/packages/microsoft.ml.onnxruntime.directml.1.24.4.nupkg",
        )
        LINUX_X64 -> {
            val official = "https://github.com/microsoft/onnxruntime/releases/download/v1.24.3/onnxruntime-linux-x64-1.24.3.tgz"
            val mirror = "https://ghfast.top/$official"
            if (mirrorFirst) listOf(mirror, official) else listOf(official, mirror)
        }
    }

    private fun downloadAndExtract(dir: Path, job: GenerationJob, url: String, progress: (String) -> Unit) {
        val pending = Files.createTempFile(dir, "runtime-", ".pending")
        try {
            ModelDownload(URI(url).toURL(), label, size, job, progress).save(pending)
            job.checkActive()
            progress("正在校验 $label…")
            check(Files.size(pending) == size && verifyFile(pending, job, archiveSha256)) { "$label 校验失败，请重新准备。" }
            job.checkActive()
            progress("正在解压 $label…")
            extractBinaries(pending, dir, job)
            ensureJni(dir, job)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    private fun extractBinaries(archive: Path, dir: Path, job: GenerationJob) {
        val staged = binaries.associateWith { Files.createTempFile(dir, "ort-", ".pending") }
        try {
            when (archiveFormat) {
                RuntimeArchiveFormat.ZIP -> extractFromZip(archive, staged, job)
                RuntimeArchiveFormat.TAR_GZ -> extractFromTarGz(
                    archive,
                    staged.entries.associate { (binary, path) -> binary.archiveEntry to path },
                    job,
                )
            }
            for ((binary, temp) in staged) {
                job.checkActive()
                check(Files.size(temp) == binary.size && verifyFile(temp, job, binary.sha256)) {
                    "$label 解压校验失败（${binary.fileName}），请重新准备。"
                }
            }
            for ((binary, temp) in staged) {
                job.checkActive()
                moveAtomically(temp, dir.resolve(binary.fileName))
            }
        } finally {
            staged.values.forEach { Files.deleteIfExists(it) }
        }
    }

    private fun extractFromZip(archive: Path, staged: Map<RuntimeBinary, Path>, job: GenerationJob) {
        ZipFile(archive.toFile()).use { zip ->
            for ((binary, temp) in staged) {
                val entry = checkNotNull(zip.getEntry(binary.archiveEntry)) {
                    "$label 压缩包缺少 ${binary.fileName}。"
                }
                zip.getInputStream(entry).use { input ->
                    copyStream(input, temp, job)
                }
            }
        }
    }

    private fun ensureJni(dir: Path, job: GenerationJob) {
        val target = dir.resolve(jniFileName)
        if (Files.isRegularFile(target, NOFOLLOW_LINKS) &&
            Files.size(target) == jniSize &&
            verifyFile(target, job, jniSha256)
        ) {
            return
        }
        Files.createDirectories(dir)
        val stream = checkNotNull(GenerationRuntime::class.java.getResourceAsStream(jniResource)) {
            "内置 ONNX JNI 桥接库缺失，请重新安装插件。"
        }
        val pending = Files.createTempFile(dir, "jni-", ".pending")
        try {
            stream.use { copyStream(it, pending, job) }
            job.checkActive()
            check(Files.size(pending) == jniSize && verifyFile(pending, job, jniSha256)) {
                "内置 ONNX JNI 桥接库校验失败，请重新安装插件。"
            }
            moveAtomically(pending, target)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    companion object {
        private const val NATIVE_PATH_PROPERTY = "onnxruntime.native.path"
        private val envLock = Any()

        fun detect(osName: String?, osArch: String?): GenerationRuntime? {
            val os = osName.orEmpty().lowercase(Locale.ROOT)
            val arch = osArch.orEmpty().lowercase(Locale.ROOT)
            if (arch !in setOf("amd64", "x86_64")) return null
            return when {
                os.startsWith("windows") -> WINDOWS_X64
                os == "linux" -> LINUX_X64
                else -> null
            }
        }

        fun current(): GenerationRuntime =
            detect(System.getProperty("os.name"), System.getProperty("os.arch"))
                ?: error("当前系统或架构暂不支持自动打轴，需使用 Windows 或 Linux x64。")

        /**
         * Scope `onnxruntime.native.path` to environment initialization so other host plugins
         * do not inherit a modified system property.
         */
        fun openEnvironment(runtimeDir: Path): OrtEnvironment = synchronized(envLock) {
            val target = runtimeDir.toAbsolutePath().normalize().toString()
            val previous = System.getProperty(NATIVE_PATH_PROPERTY)
            System.setProperty(NATIVE_PATH_PROPERTY, target)
            try {
                OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
            } finally {
                if (previous == null) System.clearProperty(NATIVE_PATH_PROPERTY)
                else System.setProperty(NATIVE_PATH_PROPERTY, previous)
            }
        }
    }
}

internal fun extractFromTarGz(archive: Path, targets: Map<String, Path>, job: GenerationJob) {
    val remaining = targets.toMutableMap()
    GZIPInputStream(Files.newInputStream(archive).buffered()).use { input ->
        val header = ByteArray(512)
        val buffer = ByteArray(128 * 1024)
        while (remaining.isNotEmpty()) {
            job.checkActive()
            val read = readFull(input, header)
            if (read == 0 || header.all { it == 0.toByte() }) break
            check(read == 512) { "运行库压缩包头部不完整。" }
            val name = tarString(header, 0, 100)
            val prefix = tarString(header, 345, 155)
            val fullName = if (prefix.isEmpty()) name else "$prefix/$name"
            val size = tarOctal(header, 124, 12)
            val typeFlag = header[156].toInt().toChar()
            val isRegular = typeFlag == '0' || typeFlag == '\u0000'
            val destination = if (isRegular) remaining.remove(fullName) else null
            if (destination != null) {
                Files.newOutputStream(destination).use { output ->
                    var left = size
                    while (left > 0) {
                        job.checkActive()
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                        if (count < 0) throw EOFException("运行库压缩包内容不完整。")
                        output.write(buffer, 0, count)
                        left -= count
                    }
                }
            } else {
                skipExact(input, size, buffer, job)
            }
            val padding = ((512 - (size % 512)) % 512)
            if (padding > 0) skipExact(input, padding, buffer, job)
        }
    }
    check(remaining.isEmpty()) { "运行库压缩包缺少必要文件：${remaining.keys.joinToString("、")}。" }
}

private fun copyStream(input: InputStream, destination: Path, job: GenerationJob) {
    Files.newOutputStream(destination).use { output ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            job.checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
        }
    }
}

private fun readFull(input: InputStream, target: ByteArray): Int {
    var offset = 0
    while (offset < target.size) {
        val count = input.read(target, offset, target.size - offset)
        if (count < 0) return offset
        offset += count
    }
    return offset
}

private fun skipExact(input: InputStream, bytes: Long, scratch: ByteArray, job: GenerationJob) {
    var left = bytes
    while (left > 0) {
        job.checkActive()
        val count = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
        if (count < 0) throw EOFException("运行库压缩包内容不完整。")
        left -= count
    }
}

private fun tarString(header: ByteArray, offset: Int, length: Int): String {
    var end = offset
    val limit = offset + length
    while (end < limit && header[end] != 0.toByte()) end++
    return String(header, offset, end - offset, Charsets.UTF_8)
}

private fun tarOctal(header: ByteArray, offset: Int, length: Int): Long {
    val raw = tarString(header, offset, length).trim()
    if (raw.isEmpty()) return 0L
    return raw.toLong(8)
}

package dev.gaboron.spwlyrics.integration

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

/** Extracts the executable for this JVM on demand, into a directory specific to its contents. */
internal class BundledFfmpeg(private val cacheDirectory: Path) {
    private enum class Target(val directory: String, val fileName: String) {
        WINDOWS("windows-x64", "ffmpeg.exe"),
        LINUX("linux-x64", "ffmpeg"),
    }

    private data class Asset(val target: Target, val bytes: ByteArray, val fingerprint: String)

    private val asset by lazy {
        val os = System.getProperty("os.name").lowercase(Locale.ROOT)
        val arch = System.getProperty("os.arch").lowercase(Locale.ROOT)
        val target = when {
            arch !in setOf("amd64", "x86_64") -> null
            os.startsWith("windows") -> Target.WINDOWS
            os == "linux" -> Target.LINUX
            else -> null
        } ?: error("当前平台不支持内置频谱解码，需使用 Windows 或 Linux x64。")
        val resource = "/native/ffmpeg/${target.directory}/${target.fileName}"
        val bytes = checkNotNull(BundledFfmpeg::class.java.getResourceAsStream(resource)) {
            "内置音频解码器缺失，请重新安装插件。"
        }.use { it.readAllBytes() }
        Asset(target, bytes, fingerprint(bytes))
    }

    @Synchronized
    fun executable(): Path {
        val (target, bytes, assetFingerprint) = asset
        val directory = cacheDirectory.resolve(target.directory).resolve(assetFingerprint)
        val executable = directory.resolve(target.fileName)
        fun matchesPackage() = Files.isRegularFile(executable, NOFOLLOW_LINKS) &&
            Files.size(executable) == bytes.size.toLong() && fingerprint(Files.readAllBytes(executable)) == assetFingerprint

        try {
            if (!matchesPackage()) {
                Files.createDirectories(directory)
                val pending = Files.createTempFile(directory, "ffmpeg-", ".pending")
                Files.write(pending, bytes)
                // Set the mode before publishing so concurrent readers see an executable.
                if (target == Target.LINUX) Files.setPosixFilePermissions(pending, OWNER_EXECUTABLE)
                try {
                    Files.move(pending, executable, ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(pending, executable, REPLACE_EXISTING)
                }
            }
            if (target == Target.LINUX && !Files.isExecutable(executable)) {
                Files.setPosixFilePermissions(executable, OWNER_EXECUTABLE)
            }
            check(Files.isExecutable(executable)) { "无法执行内置音频解码器，请检查缓存目录是否允许执行。" }
        } catch (error: java.io.IOException) {
            throw IllegalStateException("无法准备内置音频解码器，请检查缓存目录权限后重试。", error)
        }
        return executable.toAbsolutePath()
    }

    private companion object {
        val OWNER_EXECUTABLE = PosixFilePermissions.fromString("rwx------")
        fun fingerprint(bytes: ByteArray): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}

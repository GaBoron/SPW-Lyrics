package com.spw.lyrics.timing

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale

/** 仅处理路径文本规范化与格式判定，不触碰宿主服务或耗时 IO。 */
internal object PathRules {
    private val SCAN_AUDIO_EXTENSIONS = setOf(
        "flac", "mp3", "m4a", "mp4", "ogg", "wav", "aiff", "aif",
        "opus", "aac", "wv", "ape", "alac"
    )

    private val EMBEDDED_WRITE_EXTENSIONS = setOf(
        "flac", "mp3", "m4a", "mp4", "ogg"
    )

    fun toDisplayFsPath(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        if (s.startsWith("file:///", ignoreCase = true)) {
            s = s.substring(8)
            s = runCatching {
                URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8)
            }.getOrDefault(s)
        } else if (s.startsWith("file://", ignoreCase = true)) {
            s = s.substring(7)
            s = runCatching {
                URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8)
            }.getOrDefault(s)
        }
        s = s.replace('\\', '/')
        while (s.length > 3 && s.endsWith('/')) {
            s = s.dropLast(1)
        }
        return s
    }

    fun normalizePathKey(raw: String): String =
        toDisplayFsPath(raw).lowercase(Locale.ROOT)

    fun extensionOf(rawPath: String): String {
        val display = toDisplayFsPath(rawPath)
        val fileName = display.substringAfterLast('/')
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return ""
        return fileName.substring(dot + 1).lowercase(Locale.ROOT)
    }

    fun isSupportedScanAudio(ext: String): Boolean = ext.lowercase(Locale.ROOT) in SCAN_AUDIO_EXTENSIONS

    fun isSupportedEmbeddedWriteAudio(ext: String): Boolean = ext.lowercase(Locale.ROOT) in EMBEDDED_WRITE_EXTENSIONS

    /** 判断音轨路径是否为可独立读写的本地普通音频文件（排除远程 Vri 与 CUE 分轨）。 */
    fun resolveLocalAudioPath(raw: String): Result<Path> {
        val display = toDisplayFsPath(raw)
        if (display.isEmpty()) return Result.failure(IllegalArgumentException("音轨路径为空"))
        if (display.contains("://") || display.startsWith("//")) {
            return Result.failure(IllegalArgumentException("不支持远程流媒体或虚拟 Vri 音轨"))
        }
        if (display.contains('#')) {
            return Result.failure(IllegalArgumentException("不支持 CUE 分轨等虚拟切片音轨"))
        }
        val path = runCatching { Path.of(display).normalize() }.getOrElse {
            return Result.failure(IllegalArgumentException("无效本地路径"))
        }
        if (!path.isAbsolute) {
            return Result.failure(IllegalArgumentException("需要本地绝对路径"))
        }
        val ext = extensionOf(display)
        if (!isSupportedScanAudio(ext)) {
            return Result.failure(IllegalArgumentException("不支持的音频格式: .$ext"))
        }
        return Result.success(path)
    }

    fun isOrdinaryExistingFile(path: Path): Boolean = try {
        val attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        attrs.isRegularFile && !attrs.isSymbolicLink
    } catch (_: Exception) {
        false
    }

    fun siblingWithExtension(audioPath: Path, extensionNoDot: String): Path {
        val name = audioPath.fileName?.toString().orEmpty()
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        return audioPath.resolveSibling("$stem.$extensionNoDot")
    }
}

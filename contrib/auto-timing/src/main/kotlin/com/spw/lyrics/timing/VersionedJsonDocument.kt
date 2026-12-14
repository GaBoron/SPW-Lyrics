package com.spw.lyrics.timing

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal sealed interface JsonLoadResult {
    data object Missing : JsonLoadResult
    data class Loaded(val value: JSONObject) : JsonLoadResult
    data object Corrupt : JsonLoadResult
    data class IoFailure(val cause: Exception) : JsonLoadResult
    data class UnsupportedVersion(val version: Int) : JsonLoadResult
}

internal interface JsonFileAccess {
    fun read(path: Path): String?
    fun writeAtomic(path: Path, content: String)
}

internal object NioJsonFileAccess : JsonFileAccess {
    override fun read(path: Path): String? = try {
        Files.readString(path, StandardCharsets.UTF_8)
    } catch (_: NoSuchFileException) {
        null
    }

    override fun writeAtomic(path: Path, content: String) {
        path.parent?.let(Files::createDirectories)
        val temporary = path.resolveSibling("${path.fileName}.${UUID.randomUUID()}.tmp")
        Files.writeString(temporary, content, StandardCharsets.UTF_8)
        try {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

internal class VersionedJsonDocument(
    val path: Path,
    private val maximumVersion: Int,
    private val access: JsonFileAccess = NioJsonFileAccess,
    private val prettyPrint: Boolean = true,
    private val validShape: (JSONObject) -> Boolean = { true }
) {
    private val lock = locks.computeIfAbsent(path.toAbsolutePath().normalize()) { Any() }

    @Volatile
    private var lastLoad: JsonLoadResult = JsonLoadResult.Missing

    fun load(): JsonLoadResult = synchronized(lock) { readLocked().also { lastLoad = it } }

    fun warning(): String? = when (val result = lastLoad) {
        JsonLoadResult.Corrupt -> "${path.fileName} 内容损坏，原文件已保留；修复或移出该文件后重试。"
        is JsonLoadResult.IoFailure -> "${path.fileName} 无法读取，原文件已保留；请检查文件权限与磁盘状态。"
        is JsonLoadResult.UnsupportedVersion -> "${path.fileName} 使用较新的数据版本 ${result.version}，请升级插件后再试。"
        else -> null
    }

    fun write(value: JSONObject) = synchronized(lock) {
        val current = readLocked()
        lastLoad = current
        check(current is JsonLoadResult.Missing || current is JsonLoadResult.Loaded) {
            warning() ?: "无法安全保存 ${path.fileName}，原文件已保留。"
        }
        writeLocked(value)
    }

    fun initializeIfMissing(value: JSONObject): JsonLoadResult = synchronized(lock) {
        val current = readLocked()
        lastLoad = current
        if (current == JsonLoadResult.Missing) writeLocked(value) else current
    }

    private fun writeLocked(value: JSONObject): JsonLoadResult.Loaded {
        check(validShape(value)) { "${path.fileName} 的待保存数据不完整。" }
        access.writeAtomic(path, if (prettyPrint) value.toString(2) else value.toString())
        return JsonLoadResult.Loaded(value).also { lastLoad = it }
    }

    private fun readLocked(): JsonLoadResult {
        val text = try {
            access.read(path)
        } catch (error: Exception) {
            if (error !is IOException && error !is SecurityException) throw error
            TimingLog.warnOnce(
                "json-read:${path.toAbsolutePath().normalize()}:${error.javaClass.name}",
                "${path.fileName} 读取失败（${error.javaClass.simpleName}）"
            )
            return JsonLoadResult.IoFailure(error)
        } ?: return JsonLoadResult.Missing

        val obj = try {
            JSONObject(text)
        } catch (_: JSONException) {
            return JsonLoadResult.Corrupt
        }
        val version = if (obj.has("schemaVersion")) obj.optInt("schemaVersion", -1) else 1
        if (version > maximumVersion) return JsonLoadResult.UnsupportedVersion(version)
        if (version < 1 || !validShape(obj)) return JsonLoadResult.Corrupt
        return JsonLoadResult.Loaded(obj)
    }

    companion object {
        private val locks = ConcurrentHashMap<Path, Any>()
    }
}

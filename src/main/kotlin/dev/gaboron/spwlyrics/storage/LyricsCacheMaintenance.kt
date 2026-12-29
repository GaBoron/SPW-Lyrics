package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.io.IOException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

internal const val LYRICS_PREFIX = 7
internal val lyricsName = Regex("""(.{1,60}-.{1,60}(?: \(\d+\))?)-(?<key>[a-f0-9]{$LYRICS_PREFIX})\.json(?<temp>\d{1,20}\.tmp)?""")

private fun Path.attributes() = Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

internal fun Path.safeDirectory(): Boolean = Files.isDirectory(this, NOFOLLOW_LINKS) &&
    runCatching { attributes() }.getOrNull()?.let { it.isDirectory && !it.isOther && !it.isSymbolicLink } == true

internal data class CacheFileStamp(val fileKey: Any?, val modified: FileTime, val size: Long)

internal data class InspectedCacheFile(
    val stamp: CacheFileStamp,
    val trackKey: String,
    val cachedAtMs: Long,
    val origin: CacheOrigin?,
)

internal class CacheFile(
    val path: Path,
    val prefix: String,
    val temporary: Boolean,
    private val attributes: BasicFileAttributes,
) {
    val size = attributes.size()
    val modified = attributes.lastModifiedTime().toInstant()
    val stamp = CacheFileStamp(attributes.fileKey(), attributes.lastModifiedTime(), size)

    // Atomic replacement changes the file ID even for same-size writes in the same clock tick.
    fun unchanged(): Boolean {
        if (!path.parent.parent.safeDirectory() || !path.parent.safeDirectory()) return false
        val now = try {
            path.attributes()
        } catch (_: NoSuchFileException) {
            return false
        }
        return now.isRegularFile && !now.isOther && now.fileKey() == attributes.fileKey() &&
            now.lastModifiedTime() == attributes.lastModifiedTime() && now.size() == size
    }
}

/** Inspect outside playback locks. Only the final compare and mutation use the writer's stripe. */
internal class LyricsCacheMaintenance(
    private val root: Path,
    private val now: Instant,
    private val ttl: Duration,
    private val limitBytes: Long,
    private val removed: (CacheOrigin) -> Boolean,
    private val inspected: MutableMap<Path, InspectedCacheFile> = ConcurrentHashMap(),
    private val readRecord: (Path) -> LyricsCacheRecord? = LyricsCacheRecord::read,
) {
    fun run(members: Map<String, TrackQuery>?, change: (CacheFile, LyricsCacheRecord?) -> Boolean) {
        val directory = root.resolve("歌词")
        if (!root.safeDirectory() || !directory.safeDirectory()) return
        val staleBefore = now.minus(Duration.ofDays(1))
        val temporaryPlayback = mutableListOf<CacheFile>()
        val seen = HashSet<Path>()

        fun applyChange(file: CacheFile, update: LyricsCacheRecord?): Boolean = try {
            change(file, update)
        } catch (_: NoSuchFileException) {
            false
        } catch (failure: IOException) {
            PluginLog.taskFailure("跳过无法维护的歌词缓存文件：${file.path.fileName}", failure)
            false
        }

        fun readOrSkip(path: Path): Pair<Boolean, LyricsCacheRecord?> = try {
            true to readRecord(path)
        } catch (_: NoSuchFileException) {
            false to null
        } catch (failure: IOException) {
            PluginLog.taskFailure("跳过无法读取的歌词缓存文件：${path.fileName}", failure)
            false to null
        }

        Files.newDirectoryStream(directory).use { entries ->
            for (path in entries) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val attrs = try {
                    path.attributes()
                } catch (_: NoSuchFileException) {
                    continue
                } catch (failure: IOException) {
                    PluginLog.taskFailure("跳过无法访问的歌词缓存项：${path.fileName}", failure)
                    continue
                }
                if (attrs.isSymbolicLink || attrs.isOther) continue
                if (attrs.isDirectory) {
                    deleteDirectorySafely(path)
                    continue
                }
                if (!attrs.isRegularFile) continue
                val name = path.fileName.toString()
                val match = lyricsName.matchEntire(name)
                if (match == null) {
                    if (name.endsWith(".tmp") && attrs.lastModifiedTime().toInstant().isAfter(staleBefore)) continue
                    runCatching { Files.deleteIfExists(path) }
                        .onFailure { PluginLog.taskFailure("跳过无法删除的非规范缓存文件：$name", it) }
                    continue
                }
                val file = CacheFile(
                    path, match.groups["key"]!!.value.take(LYRICS_PREFIX), match.groups["temp"] != null, attrs,
                )
                if (file.temporary) {
                    if (!file.modified.isAfter(staleBefore)) applyChange(file, null)
                    continue
                }
                seen.add(file.path)
                // Reuse validated metadata from an earlier startup or maintenance scan when the file is unchanged.
                val remembered = inspected[file.path]?.takeIf {
                    it.stamp == file.stamp && it.trackKey.startsWith(file.prefix)
                }
                var record: LyricsCacheRecord? = null
                val summary = if (remembered != null) {
                    remembered
                } else {
                    val (readable, loaded) = readOrSkip(file.path)
                    if (!readable) continue
                    if (loaded == null || !loaded.track.key.startsWith(file.prefix)) {
                        inspected.remove(file.path)
                        applyChange(file, null)
                        continue
                    }
                    record = loaded
                    InspectedCacheFile(file.stamp, loaded.track.key, loaded.cachedAtMs, loaded.origin)
                        .also { inspected[file.path] = it }
                }
                // Startup invalidation is independent of library access and playback retention.
                if (members == null) continue
                val member = members[summary.trackKey]
                val origin = summary.origin
                if (member != null) {
                    val owner = CacheOrigin(member.path, member.trackId, inLibrary = true)
                    if (origin != owner) {
                        val full = record ?: run {
                            val (readable, loaded) = readOrSkip(file.path)
                            if (!readable) continue
                            loaded
                        }
                        if (full == null || !full.track.key.startsWith(file.prefix)) {
                            inspected.remove(file.path)
                            applyChange(file, null)
                            continue
                        }
                        if (applyChange(file, full.copy(origin = owner))) {
                            val updatedAttrs = runCatching { file.path.attributes() }.getOrNull()
                            if (updatedAttrs != null) {
                                inspected[file.path] = InspectedCacheFile(
                                    CacheFileStamp(updatedAttrs.fileKey(), updatedAttrs.lastModifiedTime(), updatedAttrs.size()),
                                    full.track.key,
                                    full.cachedAtMs,
                                    owner,
                                )
                            } else {
                                inspected.remove(file.path)
                            }
                        }
                    }
                } else if (origin?.inLibrary == true) {
                    if (removed(origin) && applyChange(file, null)) {
                        inspected.remove(file.path)
                    }
                } else if (origin == null || removed(origin)) {
                    if (Instant.ofEpochMilli(summary.cachedAtMs).isBefore(now.minus(ttl))) {
                        if (applyChange(file, null)) inspected.remove(file.path)
                    } else {
                        temporaryPlayback.add(file)
                    }
                }
            }
        }
        inspected.keys.retainAll(seen)
        var bytes = temporaryPlayback.sumOf { it.size }
        for (file in temporaryPlayback.sortedBy { it.modified }) {
            if (bytes <= limitBytes) break
            if (applyChange(file, null)) {
                bytes -= file.size
                inspected.remove(file.path)
            }
        }
    }

    private fun deleteDirectorySafely(directory: Path) {
        val attrs = try {
            directory.attributes()
        } catch (_: Exception) {
            return
        }
        if (attrs.isSymbolicLink || attrs.isOther || !attrs.isDirectory) return
        runCatching {
            Files.newDirectoryStream(directory).use { children ->
                for (child in children) {
                    val childAttrs = try {
                        child.attributes()
                    } catch (_: Exception) {
                        continue
                    }
                    if (childAttrs.isSymbolicLink || childAttrs.isOther) continue
                    if (childAttrs.isDirectory) deleteDirectorySafely(child)
                    else if (childAttrs.isRegularFile) {
                        runCatching { Files.deleteIfExists(child) }
                            .onFailure { PluginLog.taskFailure("跳过无法删除的缓存文件：${child.fileName}", it) }
                    }
                }
            }
        }.onFailure { PluginLog.taskFailure("跳过无法访问的缓存目录：${directory.fileName}", it) }
        try {
            Files.deleteIfExists(directory)
        } catch (_: DirectoryNotEmptyException) {
            // Leave directory if a skipped symlink or locked file remains inside.
        } catch (failure: IOException) {
            PluginLog.taskFailure("跳过无法删除的缓存目录：${directory.fileName}", failure)
        }
    }
}

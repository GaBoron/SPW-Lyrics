package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant

internal const val LYRICS_PREFIX = 7
internal val lyricsName = Regex("""(.{1,60}-.{1,60}(?: \(\d+\))?)-(?<key>[a-f0-9]{$LYRICS_PREFIX})\.json(?<temp>\d{1,20}\.tmp)?""")

private fun Path.attributes() = Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

internal fun Path.safeDirectory(): Boolean = Files.isDirectory(this, NOFOLLOW_LINKS) &&
    attributes().let { it.isDirectory && !it.isOther && !it.isSymbolicLink }

internal class CacheFile(
    val path: Path,
    val prefix: String,
    val temporary: Boolean,
    private val attributes: BasicFileAttributes,
) {
    val size = attributes.size()
    val modified = attributes.lastModifiedTime().toInstant()

    // Atomic replacement changes the file ID even for same-size writes in the same clock tick.
    fun unchanged(): Boolean {
        if (!path.parent.parent.safeDirectory() || !path.parent.safeDirectory()) return false
        val now = path.attributes()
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
) {
    fun run(members: Map<String, TrackQuery>?, change: (CacheFile, LyricsCacheRecord?) -> Boolean) {
        val directory = root.resolve("歌词")
        if (!root.safeDirectory() || !directory.safeDirectory()) return
        val staleBefore = now.minus(Duration.ofDays(1))
        val temporaryPlayback = mutableListOf<CacheFile>()
        Files.newDirectoryStream(directory).use { entries ->
            for (path in entries) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val attrs = try {
                    path.attributes()
                } catch (_: java.nio.file.NoSuchFileException) {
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
                    continue
                }
                val file = CacheFile(
                    path, match.groups["key"]!!.value.take(LYRICS_PREFIX), match.groups["temp"] != null, attrs,
                )
                if (file.temporary) {
                    if (!file.modified.isAfter(staleBefore)) change(file, null)
                    continue
                }
                val cached = try {
                    LyricsCacheRecord.read(file.path)
                } catch (_: java.nio.file.NoSuchFileException) {
                    continue
                }
                if (cached == null || !cached.track.key.startsWith(file.prefix)) {
                    change(file, null)
                    continue
                }
                // Startup invalidation is independent of library access and playback retention.
                if (members == null) continue
                val member = members[cached.track.key]
                val origin = cached.origin
                if (member != null) {
                    val owner = CacheOrigin(member.path, member.trackId, inLibrary = true)
                    if (origin != owner) change(file, cached.copy(origin = owner))
                } else if (origin?.inLibrary == true) {
                    if (removed(origin)) change(file, null)
                } else if (origin == null || removed(origin)) {
                    if (Instant.ofEpochMilli(cached.cachedAtMs).isBefore(now.minus(ttl))) change(file, null)
                    else temporaryPlayback.add(file)
                }
            }
        }
        var bytes = temporaryPlayback.sumOf { it.size }
        for (file in temporaryPlayback.sortedBy { it.modified }) {
            if (bytes <= limitBytes) break
            if (change(file, null)) bytes -= file.size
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
                    else if (childAttrs.isRegularFile) runCatching { Files.deleteIfExists(child) }
                }
            }
        }
        try {
            Files.deleteIfExists(directory)
        } catch (_: DirectoryNotEmptyException) {
            // Leave directory if a skipped symlink remains inside.
        }
    }
}

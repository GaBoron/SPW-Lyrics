package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant

internal const val LYRICS_PREFIX = 7
internal val lyricsName = Regex("""(.{1,60}-.{1,60}(?: \(\d+\))?)-(?<key>[a-f0-9]{$LYRICS_PREFIX})\.json(?<temp>\d{1,20}\.tmp)?""")
private val legacyName = Regex("""(.{1,120}) \[(?<key>[a-f0-9]{12})]\.json(?<temp>\d{1,20}\.tmp)?""")
private val obsolete = Regex("""lyrics-(?<key>[a-f0-9]{64})\.json(?<temp>\d{1,20}\.tmp)?""")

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
        if (!root.safeDirectory()) return
        // The old flat layout has no reader. Never include override-*.json or other plugin data.
        scan(root, obsolete) { file -> change(file, null) }
        if (!directory.safeDirectory()) return
        val temporaryPlayback = mutableListOf<CacheFile>()
        scan(directory, legacyName) { file -> change(file, null) }
        scan(directory, lyricsName) { file ->
            if (file.temporary) {
                change(file, null)
                return@scan
            }
            val cached = try {
                LyricsCacheRecord.read(file.path)
            } catch (_: java.nio.file.NoSuchFileException) {
                return@scan
            }
            if (cached == null || !cached.track.key.startsWith(file.prefix)) {
                change(file, null)
                return@scan
            }
            // Startup invalidation is independent of library access and playback retention.
            if (members == null) return@scan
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
        var bytes = temporaryPlayback.sumOf { it.size }
        for (file in temporaryPlayback.sortedBy { it.modified }) {
            if (bytes <= limitBytes) break
            if (change(file, null)) bytes -= file.size
        }
    }

    private fun scan(directory: Path, pattern: Regex, visit: (CacheFile) -> Unit) {
        Files.newDirectoryStream(directory).use { entries ->
            for (path in entries) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val match = pattern.matchEntire(path.fileName.toString()) ?: continue
                val attrs = try {
                    path.attributes()
                } catch (_: java.nio.file.NoSuchFileException) {
                    continue
                }
                if (!attrs.isRegularFile || attrs.isOther) continue
                val file = CacheFile(
                    path, match.groups["key"]!!.value.take(LYRICS_PREFIX), match.groups["temp"] != null, attrs,
                )
                if (file.temporary && file.modified.isAfter(now.minus(Duration.ofDays(1)))) continue
                visit(file)
            }
        }
    }
}

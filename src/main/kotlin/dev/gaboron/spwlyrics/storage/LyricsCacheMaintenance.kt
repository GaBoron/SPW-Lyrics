package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val readable = Regex("""(.{1,120}) \[(?<key>[a-f0-9]{12})]\.json(?<temp>\d{1,20}\.tmp)?""")
private val obsolete = Regex("""lyrics-(?<key>[a-f0-9]{64})\.json(?<temp>\d{1,20}\.tmp)?""")

private fun Path.attributes() = Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

private fun Path.safeDirectory(): Boolean = attributes().let { it.isDirectory && !it.isOther && !it.isSymbolicLink }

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
    private val json: Json,
    private val now: Instant,
    private val ttl: Duration,
    private val limitBytes: Long,
    private val removed: (CacheOrigin) -> Boolean,
) {
    fun run(members: Map<String, List<TrackQuery>>, change: (CacheFile, CachedLyrics?) -> Boolean) {
        val directory = root.resolve("歌词")
        if (!root.safeDirectory()) return
        // The old flat layout has no reader. Never include override-*.json or other plugin data.
        scan(root, obsolete) { file, _ -> change(file, null) }
        if (!directory.safeDirectory()) return
        val temporaryPlayback = mutableListOf<CacheFile>()
        scan(directory, readable) { file, match ->
            if (file.temporary) {
                change(file, null)
                return@scan
            }
            // Bound deserialization even if a foreign or malformed file has a matching name.
            if (file.size > 32L * 1024 * 1024) return@scan
            val tracks = members[file.prefix]
            if (tracks != null && tracks.size != 1) return@scan
            val cached = try {
                val content = Files.newInputStream(file.path, READ, NOFOLLOW_LINKS).bufferedReader().use { it.readText() }
                json.decodeFromString<CachedLyrics>(content)
            } catch (_: SerializationException) {
                change(file, null)
                return@scan
            }
            if (cached.modelVersion > LYRICS_CACHE_MODEL_VERSION) return@scan
            if (cached.modelVersion < LYRICS_CACHE_MODEL_VERSION ||
                (cached.document.format == LyricsFormat.TTML && cached.document.rawTtml == null)
            ) {
                change(file, null)
                return@scan
            }

            val member = tracks?.single()
            val origin = cached.origin
            if (member != null) {
                // Remember ownership across restarts, including for pre-maintenance cache entries.
                val owner = CacheOrigin(member.path, member.trackId, inLibrary = true)
                if (origin != owner) change(file, cached.copy(origin = owner))
            } else if (origin?.inLibrary == true) {
                if (removed(origin)) change(file, null)
            } else if (match.groupValues[1] == "外部歌词" || (origin != null && removed(origin))) {
                if (Instant.ofEpochMilli(cached.savedAtEpochMs).isBefore(now.minus(ttl))) change(file, null)
                else temporaryPlayback.add(file)
            }
            // Unmatched historical local entries lack a path. Absence alone cannot prove removal.
        }
        var bytes = temporaryPlayback.sumOf { it.size }
        for (file in temporaryPlayback.sortedBy { it.modified }) {
            if (bytes <= limitBytes) break
            if (change(file, null)) bytes -= file.size
        }
    }

    private fun scan(directory: Path, pattern: Regex, visit: (CacheFile, MatchResult) -> Unit) {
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
                    path, match.groups["key"]!!.value.take(12), match.groups["temp"] != null, attrs,
                )
                if (file.temporary && file.modified.isAfter(now.minus(Duration.ofDays(1)))) continue
                visit(file, match)
            }
        }
    }
}

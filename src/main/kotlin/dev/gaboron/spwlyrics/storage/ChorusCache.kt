package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackChorus
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val CHORUS_CACHE_MODEL_VERSION = 1
internal const val CHORUS_CACHE_FILE_NAME = "副歌.json"

@OptIn(ExperimentalSerializationApi::class)
private val chorusJson = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
    encodeDefaults = true
    ignoreUnknownKeys = true
}

@Serializable
internal data class ChorusCacheDocument(
    val version: Int = CHORUS_CACHE_MODEL_VERSION,
    val records: Map<String, ChorusCacheEntry> = emptyMap(),
)

@Serializable
internal data class ChorusCacheEntry(
    val startMs: Long,
    val endMs: Long,
    val source: LyricsSource = LyricsSource.NETEASE,
    val remoteId: String = "",
    val cachedAtMs: Long,
) {
    fun toDomainOrNull(): TrackChorus? =
        if (startMs >= 0L && endMs > startMs) TrackChorus(startMs, endMs, source, remoteId) else null
}

/** Optional, independent metadata cache for song chorus time ranges. */
interface ChorusCache {
    fun getChorus(query: TrackQuery): TrackChorus?
    fun putChorus(query: TrackQuery, chorus: TrackChorus)
    fun removeChorus(query: TrackQuery)
}

/**
 * Persists optional chorus metadata in a single `副歌.json` file under the cache root,
 * completely decoupled from lyrics documents, manual overrides, and lyrics cache invalidation.
 */
class FileChorusCache(
    private val root: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = Duration.ofDays(90),
    private val maxEntries: Int = 5_000,
) : ChorusCache {
    private data class FileStamp(val fileKey: Any?, val modified: FileTime, val size: Long)

    private val lock = Any()
    private val storePath = root.resolve(CHORUS_CACHE_FILE_NAME)
    private val records = LinkedHashMap<String, ChorusCacheEntry>()
    private var loaded = false
    private var lastStamp: FileStamp? = null

    override fun getChorus(query: TrackQuery): TrackChorus? = synchronized(lock) {
        syncLocked()
        val entry = records[query.key] ?: return null
        if (expired(entry.cachedAtMs)) return null
        entry.toDomainOrNull()
    }

    override fun putChorus(query: TrackQuery, chorus: TrackChorus) {
        synchronized(lock) {
            syncLocked()
            val nowMs = clock.millis()
            val next = LinkedHashMap<String, ChorusCacheEntry>()
            for ((key, entry) in records) {
                if (key != query.key && !expired(entry.cachedAtMs) && entry.toDomainOrNull() != null) {
                    next[key] = entry
                }
            }
            next[query.key] = ChorusCacheEntry(
                startMs = chorus.startMs,
                endMs = chorus.endMs,
                source = chorus.source,
                remoteId = chorus.remoteId,
                cachedAtMs = nowMs,
            )
            trimToCapacity(next)
            writeLocked(next)
        }
    }

    override fun removeChorus(query: TrackQuery) {
        synchronized(lock) {
            syncLocked()
            if (!records.containsKey(query.key)) return
            val next = LinkedHashMap(records)
            next.remove(query.key)
            writeLocked(next)
        }
    }

    private fun trimToCapacity(map: LinkedHashMap<String, ChorusCacheEntry>) {
        if (map.size <= maxEntries) return
        val overflow = map.size - maxEntries
        val oldestKeys = map.entries
            .sortedBy { it.value.cachedAtMs }
            .take(overflow)
            .map { it.key }
        for (key in oldestKeys) map.remove(key)
    }

    private fun expired(epochMs: Long): Boolean =
        Instant.ofEpochMilli(epochMs).plus(ttl).isBefore(clock.instant())

    private fun syncLocked() {
        if (Files.notExists(storePath, NOFOLLOW_LINKS)) {
            if (!loaded || lastStamp != null) {
                records.clear()
                lastStamp = null
                loaded = true
            }
            return
        }
        val attrs = runCatching {
            Files.readAttributes(storePath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        }.getOrNull()
        if (attrs == null || !attrs.isRegularFile || attrs.isOther) {
            records.clear()
            lastStamp = null
            loaded = true
            return
        }
        val stamp = FileStamp(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size())
        if (loaded && stamp == lastStamp) return

        val document = readDocument(storePath)
        records.clear()
        if (document != null) {
            for ((key, entry) in document.records) {
                if (FULL_KEY.matches(key) && entry.toDomainOrNull() != null && !expired(entry.cachedAtMs)) {
                    records[key] = entry
                }
            }
        }
        lastStamp = stamp
        loaded = true
    }

    private fun readDocument(path: Path): ChorusCacheDocument? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return runCatching {
            val raw = Files.readString(path, StandardCharsets.UTF_8)
            chorusJson.decodeFromString<ChorusCacheDocument>(raw)
                .takeIf { it.version == CHORUS_CACHE_MODEL_VERSION }
        }.onFailure {
            PluginLog.taskFailure("解析副歌时间缓存失败", it)
        }.getOrNull()
    }

    private fun writeLocked(next: LinkedHashMap<String, ChorusCacheEntry>) {
        runCatching {
            Files.createDirectories(root)
            val content = chorusJson.encodeToString(
                ChorusCacheDocument(CHORUS_CACHE_MODEL_VERSION, next),
            )
            val temporary = Files.createTempFile(root, "$CHORUS_CACHE_FILE_NAME.", ".tmp")
            try {
                Files.writeString(temporary, content, StandardCharsets.UTF_8)
                try {
                    Files.move(temporary, storePath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(temporary, storePath, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(temporary)
            }
            records.clear()
            records.putAll(next)
            val attrs = Files.readAttributes(storePath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            lastStamp = FileStamp(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size())
            loaded = true
        }.onFailure {
            PluginLog.taskFailure("写入副歌时间缓存失败", it)
        }
    }

    private companion object {
        val FULL_KEY = Regex("[a-f0-9]{64}")
    }
}

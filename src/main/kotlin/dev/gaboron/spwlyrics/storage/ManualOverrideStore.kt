package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val MANUAL_OVERRIDE_STORE_VERSION = 1

@OptIn(ExperimentalSerializationApi::class)
internal val manualOverrideJson = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
    encodeDefaults = true
    ignoreUnknownKeys = true
}

@Serializable
internal data class ManualOverrideDocument(
    val version: Int = MANUAL_OVERRIDE_STORE_VERSION,
    val records: Map<String, ManualOverrideEntry> = emptyMap(),
)

@Serializable
internal data class ManualOverrideEntry(
    val track: TrackIdentity? = null,
    val override: ManualOverride,
) {
    @Serializable
    data class TrackIdentity(
        val title: String = "",
        val artists: List<String> = emptyList(),
        val album: String = "",
        val path: String = "",
        val playbackProvider: String = "",
        val playbackUri: String = "",
    ) {
        companion object {
            fun from(query: TrackQuery) = TrackIdentity(
                title = query.title,
                artists = query.artists,
                album = query.album,
                path = query.path,
                playbackProvider = query.playbackProvider,
                playbackUri = query.playbackUri,
            )
        }
    }
}

/**
 * Stores all manual track selections in a single `手动匹配.json` file indexed by full track key.
 * Manual overrides are user data and are never expired by lyrics cache maintenance.
 */
internal class ManualOverrideStore(
    private val root: Path,
    private val layout: ReadableCacheLayout,
) {
    private data class FileStamp(val fileKey: Any?, val modified: FileTime, val size: Long)
    private data class KnownIdentity(
        val key: String,
        val track: ManualOverrideEntry.TrackIdentity,
        val expectedFileNames: Set<String>,
        val isExternal: Boolean,
    )

    private val lock = Any()
    private val storePath = layout.overridesFile
    private val legacyDirectory = layout.legacyOverridesDirectory
    private val records = LinkedHashMap<String, ManualOverrideEntry>()
    private var loaded = false
    private var lastStamp: FileStamp? = null
    private var corrupted = false

    fun get(query: TrackQuery): ManualOverride? = synchronized(lock) {
        syncLocked()
        records[query.key]?.override?.let { return it }
        if (!corrupted && Files.isDirectory(legacyDirectory, NOFOLLOW_LINKS)) {
            return importSingleLegacyLocked(query)
        }
        null
    }

    fun put(query: TrackQuery, override: ManualOverride): Boolean = synchronized(lock) {
        syncLocked()
        val next = LinkedHashMap(records)
        next[query.key] = ManualOverrideEntry(ManualOverrideEntry.TrackIdentity.from(query), override)
        if (!writeLocked(next)) return false
        removeMatchingLegacyLocked(query)
        true
    }

    fun remove(query: TrackQuery): Boolean = synchronized(lock) {
        syncLocked()
        if (corrupted) {
            PluginLog.warning("手动匹配记录文件损坏，已跳过清除以保留原文件")
            return false
        }
        if (records.containsKey(query.key)) {
            val next = LinkedHashMap(records)
            next.remove(query.key)
            if (!writeLocked(next)) return false
        }
        removeMatchingLegacyLocked(query)
    }

    fun putAndClearSaved(query: TrackQuery, override: ManualOverride, savedQuery: TrackQuery): Boolean = synchronized(lock) {
        syncLocked()
        val next = LinkedHashMap(records)
        next[query.key] = ManualOverrideEntry(ManualOverrideEntry.TrackIdentity.from(query), override)
        val clearSaved = savedQuery.key != query.key && hasSavedLyricsLockLocked(savedQuery)
        if (clearSaved) {
            next[savedQuery.key] = ManualOverrideEntry(
                ManualOverrideEntry.TrackIdentity.from(savedQuery),
                ManualOverride(local = false),
            )
        }
        if (!writeLocked(next)) return false
        removeMatchingLegacyLocked(query)
        if (clearSaved) removeMatchingLegacyLocked(savedQuery)
        true
    }

    fun removeAndClearSaved(query: TrackQuery, savedQuery: TrackQuery): Boolean = synchronized(lock) {
        syncLocked()
        if (corrupted) {
            PluginLog.warning("手动匹配记录文件损坏，已跳过清除以保留原文件")
            return false
        }
        val next = LinkedHashMap(records)
        var changed = next.remove(query.key) != null
        val clearSaved = savedQuery.key != query.key && hasSavedLyricsLockLocked(savedQuery)
        if (clearSaved) {
            next[savedQuery.key] = ManualOverrideEntry(
                ManualOverrideEntry.TrackIdentity.from(savedQuery),
                ManualOverride(local = false),
            )
            changed = true
        }
        if (changed && !writeLocked(next)) return false
        val removed = removeMatchingLegacyLocked(query)
        if (clearSaved) removeMatchingLegacyLocked(savedQuery)
        removed
    }

    /**
     * One-time safe import of legacy per-track files from `手动匹配/`.
     * Files whose full 64-character identity cannot be uniquely confirmed are left untouched.
     * The legacy directory is removed only after all imported records are verified and no files remain.
     */
    fun importLegacy(knownTracks: Collection<TrackQuery> = emptyList()) {
        synchronized(lock) {
            if (!legacyDirectory.safeDirectory()) return
            syncLocked()
            if (corrupted) return

            val legacyFiles = listLegacyRegularFiles()
            if (legacyFiles.isEmpty()) {
                tryRemoveEmptyLegacyDirectory()
                return
            }

            val knownByPrefix = collectKnownIdentities(knownTracks)
            val next = LinkedHashMap(records)
            val imported = mutableListOf<Triple<Path, String, ManualOverride>>()
            val alreadyPresent = mutableListOf<Pair<Path, String>>()

            for (file in legacyFiles) {
                val fileName = file.fileName.toString()
                val match = LEGACY_FILE_NAME.matchEntire(fileName) ?: continue
                val label = match.groups["label"]!!.value
                val prefix = match.groups["prefix"]!!.value
                val parsed = readLegacyOverride(file) ?: continue

                val candidates = knownByPrefix[prefix].orEmpty().filter { candidate ->
                    if (!candidate.isExternal) {
                        fileName in candidate.expectedFileNames
                    } else if (candidate.expectedFileNames.isNotEmpty()) {
                        fileName in candidate.expectedFileNames
                    } else {
                        label != UNKNOWN_LOCAL_LABEL
                    }
                }
                if (candidates.size != 1) continue

                val identity = candidates.single()
                if (next.containsKey(identity.key)) {
                    alreadyPresent += file to identity.key
                } else {
                    next[identity.key] = ManualOverrideEntry(identity.track, parsed)
                    imported += Triple(file, identity.key, parsed)
                }
            }

            if (imported.isEmpty() && alreadyPresent.isEmpty()) {
                tryRemoveEmptyLegacyDirectory()
                return
            }

            if (imported.isNotEmpty() && !writeLocked(next)) return

            val verified = readDocument(storePath) ?: return
            for ((file, key, expected) in imported) {
                if (verified.records[key]?.override == expected) {
                    runCatching { Files.deleteIfExists(file) }
                }
            }
            for ((file, key) in alreadyPresent) {
                if (verified.records.containsKey(key)) {
                    runCatching { Files.deleteIfExists(file) }
                }
            }
            tryRemoveEmptyLegacyDirectory()
        }
    }

    private fun importSingleLegacyLocked(query: TrackQuery): ManualOverride? {
        if (!legacyDirectory.safeDirectory()) return null
        val legacyPath = layout.legacyOverridePaths(query).firstOrNull { Files.isRegularFile(it, NOFOLLOW_LINKS) }
            ?: return null
        val parsed = readLegacyOverride(legacyPath) ?: return null
        val next = LinkedHashMap(records)
        next[query.key] = ManualOverrideEntry(ManualOverrideEntry.TrackIdentity.from(query), parsed)
        if (!writeLocked(next)) return parsed
        val verified = readDocument(storePath)
        if (verified?.records?.get(query.key)?.override == parsed) {
            runCatching { Files.deleteIfExists(legacyPath) }
            tryRemoveEmptyLegacyDirectory()
        }
        return parsed
    }

    private fun hasSavedLyricsLockLocked(savedQuery: TrackQuery): Boolean {
        val current = records[savedQuery.key]?.override ?: readLegacyOverrideLocked(savedQuery)
        return current?.let { it.embedded || it.sidecarExtension != null } == true
    }

    private fun readLegacyOverrideLocked(query: TrackQuery): ManualOverride? {
        if (!legacyDirectory.safeDirectory()) return null
        val legacyPath = layout.legacyOverridePaths(query).firstOrNull { Files.isRegularFile(it, NOFOLLOW_LINKS) }
            ?: return null
        return readLegacyOverride(legacyPath)
    }

    private fun removeMatchingLegacyLocked(query: TrackQuery): Boolean {
        if (!legacyDirectory.safeDirectory()) return true
        var allRemoved = true
        for (path in layout.legacyOverridePaths(query)) {
            if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                if (runCatching { Files.deleteIfExists(path) }.isFailure) allRemoved = false
            }
        }
        tryRemoveEmptyLegacyDirectory()
        return allRemoved
    }

    private fun collectKnownIdentities(knownTracks: Collection<TrackQuery>): Map<String, List<KnownIdentity>> {
        val byKey = LinkedHashMap<String, KnownIdentity>()

        fun register(identity: KnownIdentity) {
            val existing = byKey[identity.key]
            if (existing == null) {
                byKey[identity.key] = identity
            } else {
                val track = if (existing.track.path.isNotBlank() || existing.track.playbackUri.isNotBlank()) {
                    existing.track
                } else {
                    identity.track
                }
                byKey[identity.key] = existing.copy(
                    track = track,
                    expectedFileNames = existing.expectedFileNames + identity.expectedFileNames,
                )
            }
        }

        for (query in knownTracks) {
            register(
                KnownIdentity(
                    key = query.key,
                    track = ManualOverrideEntry.TrackIdentity.from(query),
                    expectedFileNames = layout.legacyOverrideNames(query),
                    isExternal = query.isExternalPlayback,
                ),
            )
            if (!query.isExternalPlayback && query.path.isNotBlank()) {
                val saved = TrackQuery("", emptyList(), "", path = query.path)
                register(
                    KnownIdentity(
                        key = saved.key,
                        track = ManualOverrideEntry.TrackIdentity.from(saved),
                        expectedFileNames = layout.legacyOverrideNames(saved),
                        isExternal = false,
                    ),
                )
            }
        }

        val lyricsDirectory = layout.lyricsDirectory
        if (lyricsDirectory.safeDirectory()) {
            runCatching {
                Files.newDirectoryStream(lyricsDirectory).use { entries ->
                    for (path in entries) {
                        val match = lyricsName.matchEntire(path.fileName.toString()) ?: continue
                        if (match.groups["temp"] != null) continue
                        val record = runCatching { LyricsCacheRecord.read(path) }.getOrNull() ?: continue
                        val origin = record.origin
                        if (origin != null) {
                            val query = TrackQuery(
                                title = record.track.title,
                                artists = record.track.artists,
                                album = record.track.album,
                                path = origin.path,
                            )
                            register(
                                KnownIdentity(
                                    key = record.track.key,
                                    track = ManualOverrideEntry.TrackIdentity(
                                        title = record.track.title,
                                        artists = record.track.artists,
                                        album = record.track.album,
                                        path = origin.path,
                                    ),
                                    expectedFileNames = setOf(
                                        layout.legacyLocalOverrideName(record.track.title, record.track.artists, record.track.key),
                                    ),
                                    isExternal = false,
                                ),
                            )
                            if (origin.path.isNotBlank()) {
                                val saved = TrackQuery("", emptyList(), "", path = origin.path)
                                register(
                                    KnownIdentity(
                                        key = saved.key,
                                        track = ManualOverrideEntry.TrackIdentity.from(saved),
                                        expectedFileNames = layout.legacyOverrideNames(saved),
                                        isExternal = false,
                                    ),
                                )
                            }
                            if (query.key != record.track.key) {
                                register(
                                    KnownIdentity(
                                        key = query.key,
                                        track = ManualOverrideEntry.TrackIdentity.from(query),
                                        expectedFileNames = layout.legacyOverrideNames(query),
                                        isExternal = false,
                                    ),
                                )
                            }
                        } else {
                            register(
                                KnownIdentity(
                                    key = record.track.key,
                                    track = ManualOverrideEntry.TrackIdentity(
                                        title = record.track.title,
                                        artists = record.track.artists,
                                        album = record.track.album,
                                    ),
                                    expectedFileNames = emptySet(),
                                    isExternal = true,
                                ),
                            )
                        }
                    }
                }
            }.onFailure { PluginLog.taskFailure("扫描歌词缓存以迁移旧手动匹配失败", it) }
        }

        return byKey.values.groupBy { it.key.take(LEGACY_KEY_PREFIX_LENGTH) }
    }

    private fun listLegacyRegularFiles(): List<Path> = buildList {
        runCatching {
            Files.newDirectoryStream(legacyDirectory).use { entries ->
                for (path in entries) {
                    if (Files.isRegularFile(path, NOFOLLOW_LINKS)) add(path)
                }
            }
        }.onFailure { PluginLog.taskFailure("读取旧手动匹配目录失败", it) }
    }

    private fun readLegacyOverride(path: Path): ManualOverride? = runCatching {
        val raw = Files.readString(path, StandardCharsets.UTF_8)
        manualOverrideJson.decodeFromString<ManualOverride>(raw)
            .takeIf { it.modelVersion == MANUAL_OVERRIDE_MODEL_VERSION }
    }.onFailure {
        PluginLog.taskFailure("读取旧手动匹配记录失败：${path.fileName}", it)
    }.getOrNull()

    private fun tryRemoveEmptyLegacyDirectory() {
        if (!legacyDirectory.safeDirectory()) return
        try {
            Files.newDirectoryStream(legacyDirectory).use { entries ->
                if (!entries.iterator().hasNext()) {
                    Files.deleteIfExists(legacyDirectory)
                }
            }
        } catch (_: DirectoryNotEmptyException) {
            // Unresolved or user-owned files remain; keep the directory intact.
        } catch (failure: Exception) {
            PluginLog.taskFailure("清理旧手动匹配目录失败", failure)
        }
    }

    private fun syncLocked() {
        if (Files.notExists(storePath, NOFOLLOW_LINKS)) {
            if (!loaded || lastStamp != null || corrupted) {
                records.clear()
                lastStamp = null
                corrupted = false
                loaded = true
            }
            return
        }
        val attrs = runCatching {
            Files.readAttributes(storePath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        }.getOrNull()
        if (attrs == null || !attrs.isRegularFile || attrs.isOther) {
            corrupted = true
            lastStamp = null
            loaded = true
            return
        }
        val stamp = FileStamp(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size())
        if (loaded && stamp == lastStamp) return

        val document = readDocument(storePath)
        if (document == null) {
            corrupted = true
            lastStamp = stamp
            loaded = true
            return
        }
        records.clear()
        for ((key, entry) in document.records) {
            if (FULL_KEY.matches(key) && entry.override.modelVersion == MANUAL_OVERRIDE_MODEL_VERSION) {
                records[key] = entry
            }
        }
        corrupted = false
        lastStamp = stamp
        loaded = true
    }

    private fun readDocument(path: Path): ManualOverrideDocument? {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return runCatching {
            val raw = Files.readString(path, StandardCharsets.UTF_8)
            manualOverrideJson.decodeFromString<ManualOverrideDocument>(raw)
                .takeIf { it.version == MANUAL_OVERRIDE_STORE_VERSION }
        }.onFailure {
            PluginLog.taskFailure("解析手动匹配记录失败", it)
        }.getOrNull()
    }

    private fun writeLocked(next: Map<String, ManualOverrideEntry>): Boolean {
        if (corrupted) {
            PluginLog.warning("手动匹配记录文件损坏，已跳过覆盖写入以保留原文件")
            return false
        }
        return runCatching {
            Files.createDirectories(root)
            val content = manualOverrideJson.encodeToString(
                ManualOverrideDocument(MANUAL_OVERRIDE_STORE_VERSION, next),
            )
            val temporary = Files.createTempFile(root, "手动匹配.json.", ".tmp")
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
            corrupted = false
            loaded = true
            true
        }.onFailure {
            PluginLog.taskFailure("写入手动匹配记录失败", it)
        }.getOrDefault(false)
    }

    private companion object {
        val FULL_KEY = Regex("[a-f0-9]{64}")
        const val LEGACY_KEY_PREFIX_LENGTH = 12
        val LEGACY_FILE_NAME = Regex("""(?<label>.+) \[(?<prefix>[a-f0-9]{$LEGACY_KEY_PREFIX_LENGTH})]\.json""")
        const val UNKNOWN_LOCAL_LABEL = "未知歌手 - 未知曲名"
    }
}

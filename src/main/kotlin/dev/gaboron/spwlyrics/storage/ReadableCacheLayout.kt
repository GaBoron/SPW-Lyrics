package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.charset.StandardCharsets
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

internal class ReadableCacheLayout(private val root: Path) {
    val lyricsDirectory: Path = root.resolve("歌词")
    val overridesFile: Path = root.resolve("手动匹配.json")
    val legacyOverridesDirectory: Path = root.resolve("手动匹配")
    val indexesDirectory: Path = root.resolve("索引")

    fun indexDirectory(name: String): Path = indexesDirectory.resolve(name)

    fun removeObsoleteIndexes() {
        fun removeFile(path: Path) {
            if (path.parent.safeDirectory() && Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                Files.deleteIfExists(path)
            }
        }
        fun removeLegacyDirectory(directory: Path, filePattern: Regex) {
            if (!directory.safeDirectory()) return
            Files.newDirectoryStream(directory).use { entries ->
                for (entry in entries) {
                    if (Files.isRegularFile(entry, NOFOLLOW_LINKS) && filePattern.matches(entry.fileName.toString())) {
                        Files.deleteIfExists(entry)
                    }
                }
            }
            try {
                Files.newDirectoryStream(directory).use { entries ->
                    if (!entries.iterator().hasNext()) Files.deleteIfExists(directory)
                }
            } catch (_: DirectoryNotEmptyException) {
                // Keep directories containing unrelated user files.
            }
        }
        if (root.safeDirectory()) {
            removeLegacyDirectory(root.resolve("AMLL 索引"), OBSOLETE_AMLL_FILES)
            removeLegacyDirectory(root.resolve("LunaBeat 索引"), OBSOLETE_LUNABEAT_FILES)
            removeLegacyDirectory(root.resolve("LrcShare 目录"), OBSOLETE_LRCSHARE_FILES)
        }
        if (root.fileName.toString() == "cache" && root.parent?.safeDirectory() == true) {
            removeFile(root.parent.resolve("amll/amll-index.jsonl"))
        }
    }

    fun prepare() {
        Files.createDirectories(lyricsDirectory)
        Files.createDirectories(indexesDirectory)
        writeInstructions()
    }

    fun lyrics(query: TrackQuery, slot: Int = 1): Path {
        // Reserve space for both components, the disambiguator and the temporary file suffix
        // on filesystems with a 255-byte name limit.
        fun part(value: String): String {
            var text = sanitize(value).take(60)
            while (text.toByteArray().size > 100) text = text.dropLast(1)
            return text.trimEnd { it.isHighSurrogate() || it == '.' || it == ' ' }
        }
        val title = part(query.title.ifBlank { "未知曲名" })
        val artist = part(query.artists.joinToString("、").ifBlank { "未知歌手" })
        val suffix = if (slot == 1) "" else " ($slot)"
        return lyricsDirectory.resolve("$title-$artist$suffix-${query.key.take(LYRICS_PREFIX)}.json")
    }

    // Index names once, without reading every document on a cache miss. External playback
    // can supply a different display title later for the same provider URI.
    private val paths by lazy {
        val index = ConcurrentHashMap<String, MutableSet<Path>>()
        if (Files.isDirectory(lyricsDirectory, NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(lyricsDirectory).use { entries ->
                for (path in entries) {
                    val match = lyricsName.matchEntire(path.fileName.toString()) ?: continue
                    if (match.groups["temp"] == null) {
                        index.getOrPut(match.groups["key"]!!.value) { linkedSetOf() }.add(path)
                    }
                }
            }
        }
        index
    }

    /** Caller holds the lock shared by all files with this seven-character prefix. */
    fun locate(query: TrackQuery, writing: Boolean = false): Pair<Path, LyricsCacheRecord?> {
        check(Files.notExists(root, NOFOLLOW_LINKS) || root.safeDirectory())
        check(Files.notExists(lyricsDirectory, NOFOLLOW_LINKS) || lyricsDirectory.safeDirectory())
        val key = query.key
        val prefix = key.take(LYRICS_PREFIX)
        val preferred = lyrics(query)
        if (Files.exists(preferred, NOFOLLOW_LINKS)) {
            val record = LyricsCacheRecord.read(preferred)
            if (record?.track?.key == key) return preferred to record
        }
        val candidates = paths[prefix] ?: linkedSetOf()
        candidates.removeIf { Files.notExists(it, NOFOLLOW_LINKS) }
        for (path in candidates) {
            if (path == preferred) continue
            val record = LyricsCacheRecord.read(path)
            if (record?.track?.key == key) return path to record
        }
        if (!writing) return preferred to null
        paths[prefix] = candidates
        var slot = 1
        var path = preferred
        while (Files.exists(path, NOFOLLOW_LINKS)) path = lyrics(query, ++slot)
        candidates.add(path)
        return path to null
    }

    fun legacyLocalOverrideName(title: String, artists: List<String>, key: String): String {
        val artistText = artists.take(3).joinToString("、").ifBlank { "未知歌手" }
        val titleText = title.ifBlank { "未知曲名" }
        val readable = sanitize("$artistText - $titleText").take(MAX_READABLE_LENGTH).trimEnd(' ', '.')
        return "$readable [${key.take(KEY_SUFFIX_LENGTH)}].json"
    }

    fun legacyOverrideNames(query: TrackQuery): Set<String> {
        val primary = if (query.isExternalPlayback) {
            "外部歌词 [${query.key.take(KEY_SUFFIX_LENGTH)}].json"
        } else {
            legacyLocalOverrideName(query.title, query.artists, query.key)
        }
        if (!query.isExternalPlayback) return setOf(primary)
        // Preserve selections written by the original protocol-1 integration.
        val previous = sanitize("${query.playbackProvider} - ${query.playbackUri}").take(MAX_READABLE_LENGTH)
        val protocol1 = "$previous [${query.key.take(KEY_SUFFIX_LENGTH)}].json"
        return linkedSetOf(primary, protocol1)
    }

    fun legacyOverridePaths(query: TrackQuery): List<Path> =
        legacyOverrideNames(query).map(legacyOverridesDirectory::resolve)

    private fun sanitize(value: String): String = value
        .replace(INVALID_FILE_NAME_CHARS, "_")
        .replace(Regex("\\s+"), " ")
        .trim(' ', '.')
        .ifBlank { "未知歌曲" }

    private fun writeInstructions() {
        val instructions = root.resolve("缓存说明.txt")
        if (Files.isSymbolicLink(instructions)) return
        val content = """
            SPW Lyrics 缓存目录

            “歌词”保存自动及手动加载的歌词，按“曲名-歌手-7位哈希.json”命名，删除后会在下次播放时重新获取。
            “手动匹配.json”保存手动选择的歌词来源、本地歌词锁定等用户记录，不受缓存过期清理影响；删除后会恢复自动匹配。
            “索引”保存 AMLL、LunaBeat、LrcShare 等词源的本地索引与目录，由插件自动更新，删除后会重新下载。
            “宿主Hook.properties”保存宿主页面入口定位缓存，删除后会在下次启用插件时重新生成。
        """.trimIndent()
        if (Files.isRegularFile(instructions, NOFOLLOW_LINKS) &&
            runCatching { Files.readString(instructions, StandardCharsets.UTF_8) }.getOrNull() == content
        ) return
        runCatching {
            Files.writeString(
                instructions,
                content,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
            )
        }
    }

    private companion object {
        val INVALID_FILE_NAME_CHARS = Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]")
        const val MAX_READABLE_LENGTH = 120
        const val KEY_SUFFIX_LENGTH = 12
        val OBSOLETE_AMLL_FILES = Regex("""(index\.jsonl|raw-lyrics-index\.jsonl|amll-index.*\.tmp)""")
        val OBSOLETE_LUNABEAT_FILES = Regex("""(index\.json|revision\.txt|lunabeat-.*\.tmp)""")
        val OBSOLETE_LRCSHARE_FILES = Regex("""(catalog\.json|catalog-.*\.tmp)""")
    }
}

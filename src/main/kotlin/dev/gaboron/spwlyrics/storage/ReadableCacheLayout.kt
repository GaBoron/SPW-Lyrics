package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.domain.TrackQuery
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

internal class ReadableCacheLayout(private val root: Path) {
    private val lyricsDirectory = root.resolve("歌词")
    private val overridesDirectory = root.resolve("手动匹配")

    fun removeObsoleteIndexes() {
        fun remove(path: Path) {
            if (path.parent.safeDirectory() && Files.isRegularFile(path, NOFOLLOW_LINKS)) Files.deleteIfExists(path)
        }
        if (root.safeDirectory()) remove(root.resolve("AMLL 索引/index.jsonl"))
        if (root.fileName.toString() == "cache" && root.parent?.safeDirectory() == true) {
            remove(root.parent.resolve("amll/amll-index.jsonl"))
        }
    }

    fun prepare() {
        Files.createDirectories(lyricsDirectory)
        Files.createDirectories(overridesDirectory)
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

    fun override(query: TrackQuery): Path {
        val path = overridesDirectory.resolve(overrideName(query))
        if (!query.isExternalPlayback || Files.exists(path)) return path
        // Preserve selections written by the original protocol-1 integration.
        val previous = sanitize("${query.playbackProvider} - ${query.playbackUri}").take(MAX_READABLE_LENGTH)
        val legacy = overridesDirectory.resolve("$previous [${query.key.take(KEY_SUFFIX_LENGTH)}].json")
        return legacy.takeIf(Files::isRegularFile) ?: path
    }

    private fun overrideName(query: TrackQuery): String {
        if (query.isExternalPlayback) {
            return "外部歌词 [${query.key.take(KEY_SUFFIX_LENGTH)}].json"
        }
        val artist = query.artists.take(3).joinToString("、").ifBlank { "未知歌手" }
        val title = query.title.ifBlank { "未知曲名" }
        val readable = sanitize("$artist - $title").take(MAX_READABLE_LENGTH).trimEnd(' ', '.')
        return "$readable [${query.key.take(KEY_SUFFIX_LENGTH)}].json"
    }

    private fun sanitize(value: String): String = value
        .replace(INVALID_FILE_NAME_CHARS, "_")
        .replace(Regex("\\s+"), " ")
        .trim(' ', '.')
        .ifBlank { "未知歌曲" }

    private fun writeInstructions() {
        val instructions = root.resolve("缓存说明.txt")
        if (Files.exists(instructions)) return
        runCatching {
            Files.writeString(
                instructions,
                """
                    SPW Lyrics 缓存目录

                    “歌词”保存自动及手动加载的歌词，删除后会在下次播放时重新获取。
                    “手动匹配”保存手动选择或使用本地歌词的记录，删除后会恢复自动匹配。
                    “AMLL 索引”保存 AMLL 歌词源的本地索引，由插件自动检查和更新。
                    歌词按“曲名-歌手-7位哈希”命名，手动匹配记录按“歌手 - 曲名”查找。
                """.trimIndent(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW,
            )
        }
    }

    private companion object {
        val INVALID_FILE_NAME_CHARS = Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]")
        const val MAX_READABLE_LENGTH = 120
        const val KEY_SUFFIX_LENGTH = 12
    }
}

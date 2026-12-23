package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.TextNormalizer
import dev.gaboron.spwlyrics.domain.TrackQuery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.Desktop
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Local-cached index store for LunaBeat TTML Hub (`2755337087/ttml-hub`).
 * Checks `manifest.json` revision and verifies `indexSha256` before replacing cached data.
 */
internal class LunaBeatIndexStore(
    private val cacheDirectory: Path,
    private val http: ProviderHttp,
    private val clock: Clock,
) : AutoCloseable {
    private val indexPath = cacheDirectory.resolve(INDEX_FILE_NAME)
    private val revisionPath = cacheDirectory.resolve(REVISION_FILE_NAME)
    @Volatile private var searchIndex: LunaBeatSearchIndex? = null
    private var lastRefreshAttempt: Instant? = null
    private var refreshTask: Future<*>? = null
    private var refreshing = false
    private var refreshFailure: Throwable? = null
    private val refreshListeners = mutableListOf<(ProviderSearchStatus) -> Unit>()
    @Volatile private var closed = false
    private val refreshExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "spw-lunabeat-index-refresh").apply { isDaemon = true }
    }

    fun search(query: TrackQuery, keywords: String, limit: Int, manual: Boolean = false): List<LyricsCandidate> {
        ensureCurrent()
        return searchIndex?.search(query, keywords, limit, manual).orEmpty()
    }

    @Synchronized
    fun searchManual(
        query: TrackQuery,
        keywords: String,
        limit: Int,
        onStatus: (ProviderSearchStatus) -> Unit,
    ): List<LyricsCandidate> {
        ensureCurrent()
        val status = when {
            refreshing -> ProviderSearchStatus(
                LyricsSource.LUNABEAT,
                ProviderSearchPhase.SEARCHING,
                if (searchIndex?.isEmpty == false) "正在后台更新 LunaBeat 索引，暂用本地结果。"
                else "正在后台下载 LunaBeat 索引，完成后会更新搜索结果。",
            )
            refreshFailure != null -> indexFailure(checkNotNull(refreshFailure))
            searchIndex?.isEmpty == false -> ProviderSearchStatus(
                LyricsSource.LUNABEAT,
                ProviderSearchPhase.AVAILABLE,
                "本地索引可用；本次未检查网络。",
            )
            else -> ProviderSearchStatus(LyricsSource.LUNABEAT, ProviderSearchPhase.FAILED, "索引获取失败，请稍后重试。")
        }
        onStatus(status)
        if (refreshing) refreshListeners += onStatus
        return searchIndex?.search(query, keywords, limit, manual = true).orEmpty()
    }

    private fun indexFailure(error: Throwable): ProviderSearchStatus {
        val failure = ProviderSearchFailure.status(LyricsSource.LUNABEAT, error)
        val reason = if (searchIndex?.isEmpty == false) "更新失败（使用本地索引）" else "索引获取失败"
        return failure.copy(detail = "$reason：${failure.detail}")
    }

    @Synchronized
    private fun ensureCurrent() {
        if (closed) return
        Files.createDirectories(cacheDirectory)
        if (searchIndex == null) loadIndex()
        val now = clock.instant()
        if ((searchIndex?.isEmpty == false && !isStale(now)) || !mayAttemptRefresh(now) || refreshing) return
        lastRefreshAttempt = now
        refreshing = true
        refreshTask = refreshExecutor.submit {
            val refreshed = refresh(now)
            val (listeners, status) = synchronized(this) {
                if (!closed) {
                    refreshed.onSuccess { updated ->
                        if (updated != null) searchIndex = updated
                    }
                }
                refreshing = false
                refreshFailure = refreshed.exceptionOrNull()
                val changed = refreshed.getOrNull() != null
                val status = refreshFailure?.let(::indexFailure)
                    ?: ProviderSearchStatus(
                        LyricsSource.LUNABEAT,
                        ProviderSearchPhase.AVAILABLE,
                        if (changed) "LunaBeat 索引更新成功。" else "LunaBeat 索引已是最新。",
                        resultsChanged = changed,
                    )
                refreshListeners.toList().also { refreshListeners.clear() } to status
            }
            if (!closed) listeners.forEach { runCatching { it(status) } }
        }
    }

    private fun isStale(now: Instant): Boolean = !Files.isRegularFile(indexPath) ||
        !Files.getLastModifiedTime(indexPath).toInstant().plus(INDEX_TTL).isAfter(now)

    private fun mayAttemptRefresh(now: Instant): Boolean {
        val delay = if (Files.isRegularFile(indexPath)) REFRESH_RETRY_DELAY else INITIAL_REFRESH_RETRY_DELAY
        return lastRefreshAttempt?.plus(delay)?.isAfter(now) != true
    }

    private fun refresh(now: Instant): Result<LunaBeatSearchIndex?> = runCatching {
        val manifestText = http.get(LunaBeatProvider.MANIFEST_URL)
        val manifest = providerJson.parseToJsonElement(manifestText) as JsonObject
        val schema = manifest.long("schemaVersion") ?: 1L
        check(schema == 1L || schema == 2L) { "不支持的 LunaBeat 索引版本: $schema" }
        val revision = manifest.string("revision")?.takeIf(String::isNotBlank)
            ?: error("LunaBeat manifest 缺少 revision")
        val localRevision = if (Files.isRegularFile(revisionPath)) {
            Files.readString(revisionPath, StandardCharsets.UTF_8).trim()
        } else {
            ""
        }
        if (revision == localRevision && searchIndex?.isEmpty == false) {
            Files.setLastModifiedTime(indexPath, FileTime.from(now))
            return@runCatching null
        }

        val indexFile = manifest.string("index")?.takeIf { it.isNotBlank() && !it.contains("..") && !it.startsWith("/") }
            ?: "songs.json"
        val indexBytes = http.getBytes("${LunaBeatProvider.API_BASE}/$indexFile")
        val expectedSha = manifest.string("indexSha256")?.lowercase()
        if (!expectedSha.isNullOrBlank()) {
            val actualSha = sha256Hex(indexBytes)
            check(actualSha == expectedSha) { "LunaBeat 索引 SHA-256 校验失败" }
        }
        val content = String(indexBytes, StandardCharsets.UTF_8)
        val records = parseIndex(content, expectedRevision = revision)
        check(records.isNotEmpty()) { "LunaBeat 索引没有有效歌曲" }
        val updated = LunaBeatSearchIndex(records)
        check(!closed && !Thread.currentThread().isInterrupted) { "LunaBeat index refresh cancelled" }
        writeAtomic(indexPath, indexBytes, now)
        writeAtomic(revisionPath, revision.toByteArray(StandardCharsets.UTF_8), now)
        updated
    }

    private fun writeAtomic(target: Path, bytes: ByteArray, now: Instant) {
        val temporary = Files.createTempFile(cacheDirectory, "lunabeat-", ".tmp")
        try {
            Files.write(temporary, bytes)
            Files.setLastModifiedTime(temporary, FileTime.from(now))
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (Files.exists(temporary)) {
                val recycled = runCatching {
                    Desktop.isDesktopSupported() &&
                        Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH) &&
                        Desktop.getDesktop().moveToTrash(temporary.toFile())
                }.getOrDefault(false)
                if (!recycled) PluginLog.hostWarning("LunaBeat 临时索引清理失败")
            }
        }
    }

    private fun loadIndex() {
        val loaded = if (Files.isRegularFile(indexPath)) {
            runCatching { parseIndex(Files.readString(indexPath, StandardCharsets.UTF_8), null) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        searchIndex = LunaBeatSearchIndex(loaded)
    }

    @Synchronized
    override fun close() {
        closed = true
        refreshTask?.cancel(true)
        refreshListeners.clear()
        refreshExecutor.shutdownNow()
    }

    private companion object {
        const val INDEX_FILE_NAME = "songs.json"
        const val REVISION_FILE_NAME = "revision.txt"
        val INDEX_TTL: Duration = Duration.ofHours(6)
        val INITIAL_REFRESH_RETRY_DELAY: Duration = Duration.ofSeconds(30)
        val REFRESH_RETRY_DELAY: Duration = Duration.ofMinutes(5)

        fun parseIndex(text: String, expectedRevision: String?): List<LunaBeatRecord> {
            val root = providerJson.parseToJsonElement(text) as? JsonObject ?: return emptyList()
            val schema = root.long("schemaVersion") ?: 1L
            if (schema != 1L && schema != 2L) return emptyList()
            if (expectedRevision != null) {
                val actualRevision = root.string("revision")
                check(actualRevision == null || actualRevision == expectedRevision) { "LunaBeat 索引 revision 不匹配" }
            }
            return root.array("songs").orEmpty().mapNotNull { element ->
                val obj = element.asObject() ?: return@mapNotNull null
                val id = obj.string("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val title = obj.string("title")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                val path = obj.string("path")?.takeIf {
                    it.isNotBlank() && !it.contains("..") && !it.startsWith("/")
                } ?: return@mapNotNull null
                val artists = obj.array("artists").orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
                val albumPrimary = obj.string("album")?.takeIf(String::isNotBlank)
                val albums = buildList {
                    albumPrimary?.let(::add)
                    obj.array("albums").orEmpty().mapNotNullTo(this) { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
                }.distinct()
                val sourceIds = obj.obj("sourceIds").orEmpty().mapValues { (_, value) ->
                    when (value) {
                        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
                        is JsonPrimitive -> listOfNotNull(value.content.takeIf(String::isNotBlank))
                        else -> emptyList()
                    }
                }.filterValues { it.isNotEmpty() }
                val sha = obj.string("sha256")?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                LunaBeatRecord(id, title, artists, albums, sourceIds, path, sha)
            }
        }

        fun sha256Hex(bytes: ByteArray): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}

internal class LunaBeatSearchIndex(records: List<LunaBeatRecord>) {
    val isEmpty: Boolean get() = entries.isEmpty()
    private val entries = records.map { record ->
        val normalizedTitle = searchText(record.title)
        val fields = (listOf(record.title) + record.artists + record.albums).flatMap {
            val text = searchText(it)
            listOf(text, text.replace(" ", ""))
        }.distinct()
        Entry(record, normalizedTitle, fields)
    }

    fun search(query: TrackQuery, keywords: String, limit: Int, manual: Boolean): List<LyricsCandidate> {
        if (limit <= 0) return emptyList()
        if (!manual) {
            val exact = entries.filter { entry ->
                query.externalIds.any { (platform, id) ->
                    id.isNotBlank() && entry.record.sourceIds.entries.any { (key, values) ->
                        key.equals(platform, ignoreCase = true) && id in values
                    }
                }
            }
            if (exact.isNotEmpty()) {
                return exact.distinctBy { it.record.id }
                    .take(limit)
                    .map { it.record.candidate(query.album, query.externalIds) }
            }
        }
        val text = searchText(keywords)
        val compact = text.replace(" ", "")
        val tokens = text.split(' ').filter(String::isNotBlank).distinct()
        if (tokens.isEmpty()) return emptyList()
        return entries.asSequence()
            .filter { entry -> tokens.all { token -> entry.fields.any { token in it } } }
            .sortedWith(
                compareByDescending<Entry> { entry ->
                    when {
                        entry.title.replace(" ", "") == compact -> 3
                        text in entry.title || compact in entry.title.replace(" ", "") -> 2
                        else -> 1
                    }
                }.thenByDescending { entry ->
                    TextNormalizer.similarity(query.title, entry.record.title) * 0.7 +
                        TextNormalizer.similarity(
                            query.artists.joinToString(" "),
                            entry.record.artists.joinToString(" "),
                        ) * 0.3
                },
            )
            .distinctBy { it.record.id }
            .take(limit)
            .map { it.record.candidate(query.album) }
            .toList()
    }

    private data class Entry(val record: LunaBeatRecord, val title: String, val fields: List<String>)

    private companion object {
        val NOISE = Regex("[\\[\\]【】()（）·・._-]")
        fun searchText(value: String): String = TextNormalizer.normalize(value.replace(NOISE, " "))
    }
}

internal data class LunaBeatRecord(
    val id: String,
    val title: String,
    val artists: List<String>,
    val albums: List<String>,
    val sourceIds: Map<String, List<String>>,
    val path: String,
    val sha256: String?,
) {
    fun candidate(albumQuery: String, requestedIds: Map<String, String> = emptyMap()) = LyricsCandidate(
        source = LyricsSource.LUNABEAT,
        remoteId = id,
        title = title,
        artists = artists,
        album = albums.maxByOrNull { TextNormalizer.similarity(albumQuery, it) }.orEmpty(),
        qualityHint = LyricsQuality.KARAOKE_SYNCED,
        externalIds = sourceIds.mapValues { (platform, values) ->
            requestedIds.entries.firstOrNull { it.key.equals(platform, ignoreCase = true) && it.value in values }?.value
                ?: values.firstOrNull().orEmpty()
        },
        context = buildMap {
            put("url", "${LunaBeatProvider.BASE_URL}/$path")
            sha256?.let { put("sha256", it) }
        },
    )
}

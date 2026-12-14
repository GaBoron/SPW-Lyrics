package com.spw.lyrics.timing

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * 持久化单曲逐字草稿（~/.spw-lyrics-timing/drafts/<hash>.json），
 * 支持重启后试听预览、微调偏移与 Deferred Commit 自动落盘。
 */
internal class DraftStore(
    private val draftsDir: Path = TimingLog.dataDir().resolve("drafts")
) {
    private val ioLock = Any()

    fun save(draft: StoredDraft): Result<Path> = runCatching {
        synchronized(ioLock) {
            Files.createDirectories(draftsDir)
            val file = fileFor(draft.trackKey)
            val root = JSONObject()
                .put("schemaVersion", 1)
                .put("trackKey", draft.trackKey)
                .put("audioPath", draft.audioPath)
                .put("title", draft.title)
                .put("artist", draft.artist)
                .put("effectiveOrigin", draft.effectiveOrigin?.name ?: JSONObject.NULL)
                .put("userOffsetMs", draft.userOffsetMs)
                .put("createdAtMs", draft.createdAtMs)
                .put("document", encodeFullDocument(draft.document))
            VersionedJsonDocument(file, maximumVersion = 1).write(root)
            file
        }
    }

    fun load(trackKey: String): StoredDraft? = synchronized(ioLock) {
        val file = fileFor(trackKey)
        if (!Files.isRegularFile(file)) return@synchronized null
        val doc = VersionedJsonDocument(file, maximumVersion = 1)
        val loaded = doc.load() as? JsonLoadResult.Loaded ?: return@synchronized null
        decodeDraft(loaded.value)
    }

    fun loadAll(): Map<String, StoredDraft> = synchronized(ioLock) {
        if (!Files.isDirectory(draftsDir)) return@synchronized emptyMap()
        val out = LinkedHashMap<String, StoredDraft>()
        Files.list(draftsDir).use { stream ->
            for (file in stream) {
                if (!Files.isRegularFile(file) || !file.fileName.toString().endsWith(".json")) continue
                val loaded = VersionedJsonDocument(file, maximumVersion = 1).load() as? JsonLoadResult.Loaded ?: continue
                val draft = decodeDraft(loaded.value) ?: continue
                out[draft.trackKey] = draft
            }
        }
        out
    }

    private fun decodeDraft(obj: JSONObject): StoredDraft? = runCatching {
        val originName = obj.optString("effectiveOrigin", "").takeIf { it.isNotBlank() && it != "null" }
        val origin = originName?.let { name -> LyricsOrigin.entries.firstOrNull { it.name == name } }
        val docObj = obj.getJSONObject("document")
        StoredDraft(
            trackKey = obj.getString("trackKey"),
            audioPath = obj.getString("audioPath"),
            title = obj.optString("title", ""),
            artist = obj.optString("artist", ""),
            effectiveOrigin = origin,
            document = AlignmentWorkerClient.decodeDocument(docObj),
            userOffsetMs = obj.optLong("userOffsetMs", 0L),
            createdAtMs = obj.optLong("createdAtMs", 0L)
        )
    }.getOrNull()

    private fun encodeFullDocument(doc: AlignedLyricsDocument): JSONObject =
        AlignmentWorkerClient.encodeDocument(doc)
            .put("overallConfidence", doc.overallConfidence.toDouble())
            .put("engineInfo", doc.engineInfo)

    private fun fileFor(trackKey: String): Path {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(trackKey.toByteArray(StandardCharsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return draftsDir.resolve("$digest.json")
    }
}

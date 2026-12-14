package com.spw.lyrics.timing

import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Path

internal data class CachedTrackScanEntry(
    val fingerprint: String,
    val probes: List<SourceLyricsProbe>,
    val scannedAtEpochMs: Long
)

/**
 * 曲库扫描增量缓存（~/.spw-lyrics-timing/scan_cache.json，schemaVersion = 1）。
 * 严禁在读取损坏或更高版本文件时静默覆盖。
 */
internal class ScanCacheStore(
    cachePath: Path = TimingLog.dataDir().resolve("scan_cache.json")
) {
    private val doc = VersionedJsonDocument(
        path = cachePath,
        maximumVersion = 1,
        prettyPrint = false,
        validShape = { obj -> obj.optJSONObject("entries") != null }
    )

    data class LoadSnapshot(
        val entries: Map<String, CachedTrackScanEntry>,
        val warning: String?,
        val writable: Boolean
    )

    fun loadAll(): LoadSnapshot {
        return when (val result = doc.load()) {
            JsonLoadResult.Missing -> LoadSnapshot(emptyMap(), null, true)
            is JsonLoadResult.Loaded -> {
                val obj = result.value.getJSONObject("entries")
                val out = HashMap<String, CachedTrackScanEntry>(obj.length())
                for (key in obj.keys()) {
                    val item = obj.optJSONObject(key) ?: continue
                    val fp = item.optString("fp", "")
                    if (fp.isEmpty()) continue
                    val arr = item.optJSONArray("probes") ?: continue
                    val probes = mutableListOf<SourceLyricsProbe>()
                    for (i in 0 until arr.length()) {
                        val p = arr.optJSONObject(i) ?: continue
                        val origin = runCatching { LyricsOrigin.valueOf(p.getString("origin")) }.getOrNull() ?: continue
                        val cat = runCatching { LyricsCategory.valueOf(p.getString("category")) }.getOrNull() ?: continue
                        probes += SourceLyricsProbe(
                            origin = origin,
                            category = cat,
                            singingLineCount = p.optInt("lines", 0),
                            wordSyncedLineCount = p.optInt("wordLines", 0),
                            sourcePath = p.optString("path", ""),
                            charsetName = p.optString("charset", ""),
                            previewSnippet = p.optString("snippet", "")
                        )
                    }
                    out[key] = CachedTrackScanEntry(fp, probes, item.optLong("ts", 0L))
                }
                LoadSnapshot(out, null, true)
            }
            JsonLoadResult.Corrupt, is JsonLoadResult.IoFailure, is JsonLoadResult.UnsupportedVersion ->
                LoadSnapshot(emptyMap(), doc.warning(), false)
        }
    }

    fun saveAll(entries: Map<String, CachedTrackScanEntry>) {
        val entriesObj = JSONObject()
        entries.forEach { (key, entry) ->
            val arr = JSONArray()
            entry.probes.forEach { p ->
                arr.put(
                    JSONObject()
                        .put("origin", p.origin.name)
                        .put("category", p.category.name)
                        .put("lines", p.singingLineCount)
                        .put("wordLines", p.wordSyncedLineCount)
                        .put("path", p.sourcePath)
                        .put("charset", p.charsetName)
                        .put("snippet", p.previewSnippet)
                )
            }
            entriesObj.put(
                key,
                JSONObject()
                    .put("fp", entry.fingerprint)
                    .put("ts", entry.scannedAtEpochMs)
                    .put("probes", arr)
            )
        }
        val root = JSONObject()
            .put("schemaVersion", 1)
            .put("updatedAt", System.currentTimeMillis())
            .put("entries", entriesObj)
        doc.write(root)
    }
}

package dev.gaboron.spwlyrics.integration.batchui

import dev.gaboron.spwlyrics.application.LyricsBatchItem
import dev.gaboron.spwlyrics.application.LyricsBatchItemState
import dev.gaboron.spwlyrics.application.LyricsBatchSnapshot
import dev.gaboron.spwlyrics.application.LyricsBatchState
import dev.gaboron.spwlyrics.domain.TrackQuery

internal enum class BatchTrackFilterTab(val label: String) {
    ALL("全部"),
    PENDING("等待处理"),
    SUCCEEDED("处理成功"),
    FAILED("处理失败"),
}

internal data class IndexedBatchItem(
    val index: Int,
    val key: String,
    val item: LyricsBatchItem,
)

internal data class BatchFilterCounts(
    val all: Int,
    val pending: Int,
    val searching: Int,
    val succeeded: Int,
    val completed: Int,
    val cached: Int,
    val failed: Int,
) {
    fun countFor(tab: BatchTrackFilterTab): Int = when (tab) {
        BatchTrackFilterTab.ALL -> all
        BatchTrackFilterTab.PENDING -> pending
        BatchTrackFilterTab.SUCCEEDED -> succeeded
        BatchTrackFilterTab.FAILED -> failed
    }

    companion object {
        fun from(items: List<LyricsBatchItem>): BatchFilterCounts {
            var pending = 0
            var searching = 0
            var completed = 0
            var cached = 0
            var failed = 0
            for (item in items) {
                when (item.state) {
                    LyricsBatchItemState.WAITING, LyricsBatchItemState.CANCELLED -> pending++
                    LyricsBatchItemState.SEARCHING -> {
                        pending++
                        searching++
                    }
                    LyricsBatchItemState.COMPLETED -> completed++
                    LyricsBatchItemState.CACHED -> cached++
                    LyricsBatchItemState.FAILED -> failed++
                    LyricsBatchItemState.EXCLUDED -> Unit
                }
            }
            return BatchFilterCounts(
                all = items.size,
                pending = pending,
                searching = searching,
                succeeded = completed + cached,
                completed = completed,
                cached = cached,
                failed = failed,
            )
        }
    }
}

internal fun batchResultCategory(state: LyricsBatchItemState): BatchTrackFilterTab? = when (state) {
    LyricsBatchItemState.WAITING,
    LyricsBatchItemState.SEARCHING,
    LyricsBatchItemState.CANCELLED,
    -> BatchTrackFilterTab.PENDING
    LyricsBatchItemState.COMPLETED,
    LyricsBatchItemState.CACHED,
    -> BatchTrackFilterTab.SUCCEEDED
    LyricsBatchItemState.FAILED -> BatchTrackFilterTab.FAILED
    LyricsBatchItemState.EXCLUDED -> null
}

/** Matches space-separated tokens against track title and artists, case-insensitively. */
internal fun matchesBatchTrackQuery(query: TrackQuery, keyword: String): Boolean {
    val trimmed = keyword.trim()
    if (trimmed.isEmpty()) return true
    val tokens = trimmed.split(WHITESPACE).filter(String::isNotEmpty)
    return tokens.all { token ->
        query.title.contains(token, ignoreCase = true) ||
            query.artists.any { artist -> artist.contains(token, ignoreCase = true) }
    }
}

internal fun filterBatchItems(
    items: List<LyricsBatchItem>,
    keys: List<String>,
    tab: BatchTrackFilterTab,
    keyword: String,
): List<IndexedBatchItem> {
    val result = ArrayList<IndexedBatchItem>(items.size)
    for (index in items.indices) {
        val item = items[index]
        if (tab != BatchTrackFilterTab.ALL && batchResultCategory(item.state) != tab) continue
        if (!matchesBatchTrackQuery(item.query, keyword)) continue
        result.add(IndexedBatchItem(index = index, key = keys[index], item = item))
    }
    return result
}

internal fun hasBatchTaskResults(snapshot: LyricsBatchSnapshot): Boolean =
    snapshot.state != LyricsBatchState.IDLE || snapshot.items.any {
        it.state == LyricsBatchItemState.COMPLETED ||
            it.state == LyricsBatchItemState.FAILED ||
            it.state == LyricsBatchItemState.SEARCHING
    }

internal fun defaultBatchResultsTab(counts: BatchFilterCounts): BatchTrackFilterTab = when {
    counts.succeeded > 0 -> BatchTrackFilterTab.SUCCEEDED
    counts.failed > 0 -> BatchTrackFilterTab.FAILED
    else -> BatchTrackFilterTab.PENDING
}

private val WHITESPACE = Regex("\\s+")

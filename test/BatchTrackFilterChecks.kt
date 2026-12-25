package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.LyricsBatchItem
import dev.gaboron.spwlyrics.application.LyricsBatchItemState
import dev.gaboron.spwlyrics.application.LyricsBatchSnapshot
import dev.gaboron.spwlyrics.application.LyricsBatchState
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.batchui.BatchFilterCounts
import dev.gaboron.spwlyrics.integration.batchui.BatchTrackFilterTab
import dev.gaboron.spwlyrics.integration.batchui.batchResultCategory
import dev.gaboron.spwlyrics.integration.batchui.defaultBatchResultsTab
import dev.gaboron.spwlyrics.integration.batchui.filterBatchItems
import dev.gaboron.spwlyrics.integration.batchui.hasBatchTaskResults
import dev.gaboron.spwlyrics.integration.batchui.matchesBatchTrackQuery

internal object BatchTrackFilterChecks {
    @JvmStatic
    fun main(args: Array<String>) {
        run()
        println("Batch track filter checks passed")
    }

    fun run() {
        queryMatching()
        categoryCountsAndFiltering()
        resultsTabDefaultsAndVisibility()
    }

    private fun queryMatching() {
        val track = TrackQuery("晴天", listOf("周杰伦", "Jay Chou"), album = "叶惠美", path = "a.flac")
        check(matchesBatchTrackQuery(track, ""))
        check(matchesBatchTrackQuery(track, "   "))
        check(matchesBatchTrackQuery(track, "晴天"))
        check(matchesBatchTrackQuery(track, "周杰伦"))
        check(matchesBatchTrackQuery(track, "jay"))
        check(matchesBatchTrackQuery(track, "周杰伦 晴天"))
        check(matchesBatchTrackQuery(track, "晴天   CHOU"))
        check(!matchesBatchTrackQuery(track, "七里香"))
        check(!matchesBatchTrackQuery(track, "周杰伦 七里香"))
    }

    private fun categoryCountsAndFiltering() {
        val items = listOf(
            LyricsBatchItem(TrackQuery("晴天", listOf("周杰伦"), "", path = "1.flac"), LyricsBatchItemState.WAITING),
            LyricsBatchItem(TrackQuery("夜曲", listOf("周杰伦"), "", path = "2.flac"), LyricsBatchItemState.SEARCHING, progress = 0.5),
            LyricsBatchItem(TrackQuery("富士山下", listOf("陈奕迅"), "", path = "3.flac"), LyricsBatchItemState.COMPLETED, metadataResult = "已写入 歌词"),
            LyricsBatchItem(TrackQuery("十年", listOf("陈奕迅"), "", path = "4.flac"), LyricsBatchItemState.CACHED),
            LyricsBatchItem(TrackQuery("泡沫", listOf("邓紫棋"), "", path = "5.flac"), LyricsBatchItemState.FAILED, message = "请求超时"),
            LyricsBatchItem(TrackQuery("光年之外", listOf("邓紫棋"), "", path = "6.flac"), LyricsBatchItemState.CANCELLED),
            LyricsBatchItem(TrackQuery("稻香", listOf("周杰伦"), "", path = "7.flac"), LyricsBatchItemState.EXCLUDED, selected = false),
        )
        val keys = items.map { it.query.key }

        check(batchResultCategory(LyricsBatchItemState.WAITING) == BatchTrackFilterTab.PENDING)
        check(batchResultCategory(LyricsBatchItemState.SEARCHING) == BatchTrackFilterTab.PENDING)
        check(batchResultCategory(LyricsBatchItemState.CANCELLED) == BatchTrackFilterTab.PENDING)
        check(batchResultCategory(LyricsBatchItemState.COMPLETED) == BatchTrackFilterTab.SUCCEEDED)
        check(batchResultCategory(LyricsBatchItemState.CACHED) == BatchTrackFilterTab.SUCCEEDED)
        check(batchResultCategory(LyricsBatchItemState.FAILED) == BatchTrackFilterTab.FAILED)
        check(batchResultCategory(LyricsBatchItemState.EXCLUDED) == null)

        val counts = BatchFilterCounts.from(items)
        check(counts.all == 7)
        check(counts.pending == 3 && counts.searching == 1)
        check(counts.succeeded == 2 && counts.completed == 1 && counts.cached == 1)
        check(counts.failed == 1)

        val failedOnly = filterBatchItems(items, keys, BatchTrackFilterTab.FAILED, "")
        check(failedOnly.size == 1 && failedOnly.single().index == 4 && failedOnly.single().key == keys[4])

        val succeededOnly = filterBatchItems(items, keys, BatchTrackFilterTab.SUCCEEDED, "")
        check(succeededOnly.map { it.index } == listOf(2, 3))

        val pendingOnly = filterBatchItems(items, keys, BatchTrackFilterTab.PENDING, "")
        check(pendingOnly.map { it.index } == listOf(0, 1, 5))

        val jayInAll = filterBatchItems(items, keys, BatchTrackFilterTab.ALL, "周杰伦")
        check(jayInAll.map { it.index } == listOf(0, 1, 6))

        val jayInPending = filterBatchItems(items, keys, BatchTrackFilterTab.PENDING, "周杰伦")
        check(jayInPending.map { it.index } == listOf(0, 1))
    }

    private fun resultsTabDefaultsAndVisibility() {
        val waitingItem = LyricsBatchItem(TrackQuery("A", listOf("X"), "", path = "a.flac"), LyricsBatchItemState.WAITING)
        val completedItem = LyricsBatchItem(TrackQuery("B", listOf("X"), "", path = "b.flac"), LyricsBatchItemState.COMPLETED)
        val failedItem = LyricsBatchItem(TrackQuery("C", listOf("X"), "", path = "c.flac"), LyricsBatchItemState.FAILED, message = "err")

        check(!hasBatchTaskResults(LyricsBatchSnapshot(LyricsBatchState.IDLE, listOf(waitingItem))))
        check(hasBatchTaskResults(LyricsBatchSnapshot(LyricsBatchState.COMPLETED, listOf(completedItem))))
        check(hasBatchTaskResults(LyricsBatchSnapshot(LyricsBatchState.IDLE, listOf(failedItem))))

        check(defaultBatchResultsTab(BatchFilterCounts.from(listOf(waitingItem, completedItem, failedItem))) == BatchTrackFilterTab.SUCCEEDED)
        check(defaultBatchResultsTab(BatchFilterCounts.from(listOf(waitingItem, failedItem))) == BatchTrackFilterTab.FAILED)
        check(defaultBatchResultsTab(BatchFilterCounts.from(listOf(waitingItem))) == BatchTrackFilterTab.PENDING)
    }
}

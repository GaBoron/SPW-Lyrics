package dev.gaboron.spwlyrics.integration.manualui

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.gaboron.spwlyrics.application.ManualLyricsSelection
import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsPart
import dev.gaboron.spwlyrics.domain.LyricsPlaybackContent
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.MatchEngine
import dev.gaboron.spwlyrics.domain.ProviderSearchStatus
import dev.gaboron.spwlyrics.domain.ProviderSearchPhase
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.availableParts
import dev.gaboron.spwlyrics.codec.TtmlVocalParts
import dev.gaboron.spwlyrics.codec.LyricsMetadataReader
import dev.gaboron.spwlyrics.codec.LyricsTimingOffset
import dev.gaboron.spwlyrics.codec.selectParts
import dev.gaboron.spwlyrics.storage.LyricsDelaySettings
import java.awt.EventQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Owns asynchronous requests and presentation state; domain rules stay behind operations. */
internal class ManualSearchController(private val operations: ManualSearchOperations, initialState: ManualSearchState? = null) : AutoCloseable {
    var enabledSources by mutableStateOf(orderedVisibleSources(operations.enabledSources()))
        private set
    var state by mutableStateOf(initialState ?: run {
        val visible = orderedVisibleSources(operations.enabledSources())
        val savedSource = LyricsSource.entries.firstOrNull { it.name == operations.searchSource() }
        ManualSearchState(
            sort = CandidateSort.restore(operations.candidateSort()),
            source = savedSource?.takeIf { it in visible },
            sourceStatuses = ProviderSearchStatus.unchecked(visible),
        )
    })
        private set
    var defaultContent by mutableStateOf(operations.defaultContentMode().content)
        private set
    private val workers = Executors.newFixedThreadPool(3) { task ->
        Thread(task, "spw-lyrics-manual-search").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    private var trackGeneration = 0
    private var searchGeneration = 0
    private var previewGeneration = 0
    private var automaticGeneration = 0
    private var chorusGeneration = 0
    private var trackRead: Future<*>? = null
    private var followAfterMutation = false
    private var inspection: Future<*>? = null
    private var automatic: Future<*>? = null
    private var chorusTask: Future<*>? = null

    fun searchMetadata(query: TrackQuery, importTiming: ((LyricsDocument) -> Unit)? = null) {
        if (closed || state.mutating) return
        trackRead?.cancel(true)
        ++trackGeneration
        invalidateTrackResults()
        state = ManualSearchState(query = query, source = state.source, sort = state.sort, typeFilter = CandidateType.ALL,
            metadataOnly = true, importTiming = importTiming, readingTrack = false,
            keywords = listOf(query.title, query.artists.joinToString(" ")).filter(String::isNotBlank).joinToString(" "),
            status = if (importTiming != null) "正在搜索歌词…" else "正在为编辑中的歌曲匹配在线信息与封面…")
        search()
    }

    private fun invalidateTrackResults() {
        inspection?.cancel(true)
        automatic?.cancel(true)
        chorusTask?.cancel(true)
        automaticGeneration++
        chorusGeneration++
        searchGeneration++
        previewGeneration++
    }

    fun followCurrentTrack() {
        if (state.mutating) {
            followAfterMutation = true
            return
        }
        readCurrentTrack(force = false)
    }

    fun refreshTrack() = readCurrentTrack(force = true)

    private fun readCurrentTrack(force: Boolean) {
        if (closed || state.mutating) return
        val generation = ++trackGeneration
        trackRead?.cancel(true)
        val previous = state.query.takeUnless { force || state.metadataOnly }
        state = state.copy(readingTrack = true)
        trackRead = submit({ trackGeneration == generation }, {
            val current = operations.currentQuery()
            if (current != null && current == previous) return@submit null
            val currentDoc = current?.let { runCatching { operations.currentLyrics(it) }.getOrNull() }
            val currentMainAgent = currentDoc?.let { runCatching { TtmlVocalParts.mainAgent(it) }.getOrNull() } ?: "v1"
            TrackRead(current, current?.let(operations::delay) ?: 0, current?.let(operations::applied), currentDoc, currentMainAgent)
        }, { loaded ->
            if (loaded == null) {
                state = state.copy(readingTrack = false)
                return@submit
            }
            invalidateTrackResults()
            val query = loaded.query
            state = ManualSearchState(
                query = query, keywords = query?.title.orEmpty(),
                delayText = loaded.delay.toString(), savedDelay = loaded.delay,
                applied = query?.let { loaded.applied?.let { selection -> MatchEngine.score(query, selection.candidate) } },
                appliedContent = loaded.applied?.content ?: LyricsPlaybackContent(),
                currentDocument = loaded.currentDocument,
                currentMainAgent = loaded.currentMainAgent,
                source = state.source, sort = state.sort, typeFilter = state.typeFilter, readingTrack = false,
                status = if (query == null) "请先播放歌曲，再点击“刷新歌曲”。" else "正在搜索…",
            )
            if (query != null) search()
        }, { state = state.copy(readingTrack = false); reportFailure(it) })
    }

    private data class TrackRead(
        val query: TrackQuery?,
        val delay: Int,
        val applied: ManualLyricsSelection?,
        val currentDocument: LyricsDocument?,
        val currentMainAgent: String,
    )

    fun keywords(value: String) {
        if (value != state.keywords) { invalidateSearch(); state = state.copy(keywords = value) }
    }
    fun source(value: LyricsSource?) {
        if (closed || value == state.source) return
        invalidateSearch()
        state = state.copy(source = value)
        runCatching { check(operations.saveSearchSource(value?.name)) { "来源已切换，但未能记住本次选择，请检查本地数据目录权限。" } }
            .onFailure(::reportFailure)
    }

    fun sort(value: CandidateColumn) {
        if (closed) return
        val sort = state.sort.select(value)
        state = state.copy(sort = sort)
        runCatching { check(operations.saveCandidateSort(sort.storedValue)) { "排序已切换，但未能记住本次选择，请检查本地数据目录权限。" } }
            .onFailure(::reportFailure)
    }

    fun typeFilter(value: CandidateType) {
        if (closed || state.mutating || value == state.typeFilter) return
        if (state.selected?.let(value::matches) == false) {
            previewGeneration++
            state = state.copy(selected = null, document = null, lyricsMetadata = emptyMap(), selectedChorus = null, previewing = false,
                status = if (state.searched) "" else state.status, error = false)
        }
        state = state.copy(typeFilter = value)
    }

    private fun orderedVisibleSources(raw: Set<LyricsSource>): List<LyricsSource> =
        LyricsSource.entries.filter { it != LyricsSource.LOCAL && it in raw }

    private fun invalidateSearch() {
        inspection?.cancel(true)
        searchGeneration++
        previewGeneration++
        state = state.copy(candidates = emptyList(), selected = null, document = null, lyricsMetadata = emptyMap(), selectedChorus = null,
            searching = false, previewing = false, searched = false, sourceStatuses = ProviderSearchStatus.unchecked(enabledSources),
            status = "搜索条件已更改，请点击搜索。", error = false)
    }
    fun delayText(value: String) {
        if (value.length <= 7 && value.matches(Regex("-?\\d*"))) state = state.copy(delayText = value)
    }

    fun stepDelay(delta: Int) {
        val value = state.delayValue ?: return invalidDelay()
        state = state.copy(delayText = (value + delta).coerceIn(LyricsDelaySettings.MIN_MS, LyricsDelaySettings.MAX_MS).toString())
    }

    fun search() {
        if (!state.canSearch) return
        val query = state.query ?: return
        val keywords = state.keywords.trim()
        if (keywords.isEmpty()) { status("请输入搜索关键词。", true); return }
        val source = state.source
        val generation = ++searchGeneration
        var searchRunning = false
        var refreshPending = false
        inspection?.cancel(true)
        previewGeneration++
        state = state.copy(candidates = emptyList(), selected = null, document = null, lyricsMetadata = emptyMap(), selectedChorus = null,
            sourceStatuses = ProviderSearchStatus.unchecked(enabledSources),
            searching = true, previewing = false, searched = false, status = "正在搜索…", error = false)
        refreshAutomatic(query)
        refreshChorus(query)
        lateinit var reportStatus: (ProviderSearchStatus) -> Unit
        fun loadResults() {
            searchRunning = true
            submit({ searchGeneration == generation }, { operations.search(query, keywords, source, reportStatus) }, { rows ->
                searchRunning = false
                // Late provider results update the list without interrupting selection, preview, or an apply request.
                state = state.copy(candidates = rows, searching = false, searched = true,
                    status = if (state.searching) "" else state.status)
                inspection?.cancel(true)
                inspect(rows, generation)
                if (state.selected == null) state.applied?.takeIf(state.typeFilter::matches)?.let(::select)
                if (refreshPending) {
                    refreshPending = false
                    loadResults()
                }
            }, { error ->
                searchRunning = false
                state = state.copy(searching = false, searched = true, sourceStatuses = state.sourceStatuses.mapValues { (_, status) ->
                    if (status.phase == ProviderSearchPhase.SEARCHING) status.copy(phase = ProviderSearchPhase.FAILED, detail = "搜索未完成，请重试。") else status
                })
                reportFailure(error)
            })
        }
        reportStatus = { update ->
            EventQueue.invokeLater {
                if (!closed && searchGeneration == generation && update.source in enabledSources) {
                    state = state.copy(sourceStatuses = state.sourceStatuses + (update.source to update))
                    if (update.resultsChanged) {
                        if (searchRunning) refreshPending = true else loadResults()
                    }
                }
            }
        }
        loadResults()
    }

    private fun refreshAutomatic(query: TrackQuery) {
        automatic?.cancel(true)
        val generation = ++automaticGeneration
        state = state.copy(automatic = null, automaticDocument = null, matchingAutomatic = true)
        automatic = submit({ automaticGeneration == generation }, { operations.automatic(query) }, { resolved ->
            val row = resolved?.let { MatchEngine.score(query, it.candidate.copy(qualityHint = it.document.quality)) }
            state = state.copy(automatic = row, automaticDocument = resolved?.document, matchingAutomatic = false)
        }, { state = state.copy(matchingAutomatic = false) })
    }

    private fun refreshChorus(query: TrackQuery) {
        chorusTask?.cancel(true)
        val generation = ++chorusGeneration
        chorusTask = submit({ chorusGeneration == generation }, { operations.chorus(query) }, { resolved ->
            state = state.copy(chorus = resolved)
        }, {})
    }

    private fun inspect(rows: List<CandidateScore>, generation: Int) {
        inspection = workers.submit {
            runCatching {
                operations.inspect(rows.map { it.candidate }) { candidate ->
                    EventQueue.invokeLater {
                        if (!closed && searchGeneration == generation) {
                            fun updated(row: CandidateScore) = if (sameCandidate(row.candidate, candidate))
                                row.copy(candidate = row.candidate.copy(qualityHint = candidate.qualityHint)) else row
                            state = state.copy(candidates = state.candidates.map(::updated), selected = state.selected?.let(::updated),
                                applied = state.applied?.let(::updated))
                        }
                    }
                }
            }
        }
    }

    fun select(row: CandidateScore) {
        if (closed || state.mutating || !state.typeFilter.matches(row) ||
            (!state.isAutomatic(row) && !state.isApplied(row) && state.candidates.none { sameCandidate(it.candidate, row.candidate) }) ||
            state.selected?.candidate?.let { sameCandidate(it, row.candidate) } == true && (state.previewing || state.document != null)) return
        val generation = ++previewGeneration
        val automaticDocument = state.automaticDocument.takeIf { state.isAutomatic(row) }
        val durationMs = state.query?.durationMs
        state = state.copy(selected = row, document = null, lyricsMetadata = emptyMap(), selectedChorus = null, previewing = true)
        submit({ previewGeneration == generation }, {
            val preview = (automaticDocument ?: operations.preview(row.candidate)?.document)
                ?.let { Triple(it, TtmlVocalParts.mainAgent(it), LyricsMetadataReader.read(it)) }
            val candidateChorus = if (row.candidate.source == LyricsSource.NETEASE) {
                runCatching { operations.candidateChorus(row.candidate, durationMs) }.getOrNull()
            } else null
            preview to candidateChorus
        }, { (resolved, candidateChorus) ->
            val inspected = row.copy(candidate = row.candidate.copy(qualityHint = resolved?.first?.quality))
            state = state.copy(selected = inspected, candidates = state.candidates.map { if (sameCandidate(it.candidate, row.candidate)) inspected else it },
                applied = if (state.isApplied(inspected) && resolved != null) inspected else state.applied,
                document = resolved?.first, lyricsMetadata = resolved?.third.orEmpty(), selectedChorus = candidateChorus,
                previewMainAgent = resolved?.second ?: "v1", previewing = false,
                status = if (resolved == null && row.candidate.source.hasLyrics) "歌词读取失败，点击此项可重试，或选择其他候选。" else "",
                error = resolved == null && row.candidate.source.hasLyrics)
        }, { state = state.copy(previewing = false); reportFailure(it) })
    }

    fun reloadDefaultContent() {
        if (!closed) defaultContent = operations.defaultContentMode().content
    }

    fun reloadEnabledSources() {
        if (closed) return
        val visible = orderedVisibleSources(operations.enabledSources())
        enabledSources = visible
        val activeSource = state.source?.takeIf { it in visible }
        if (activeSource != state.source) {
            invalidateSearch()
            state = state.copy(source = null, sourceStatuses = ProviderSearchStatus.unchecked(visible))
        } else {
            val filteredStatuses = state.sourceStatuses.filterKeys { it in visible }
            state = state.copy(sourceStatuses = ProviderSearchStatus.unchecked(visible) + filteredStatuses)
        }
    }

    fun apply(parts: Set<LyricsPart> = defaultContent.parts) {
        val query = state.query ?: return
        val selected = state.selected ?: return
        val candidate = selected.candidate
        val available = state.document?.availableParts().orEmpty()
        val content = defaultContent.copy(parts = parts)
        val selectedContent = content.availableIn(available)
        if (!candidate.source.hasLyrics || !state.canMutate || selectedContent.parts.isEmpty()) return
        if (state.appliedContentIn(available) == selectedContent) return
        mutate("歌词已应用并保存为当前歌曲的手动选择。", action = { operations.apply(query, candidate, content) }) {
            val appliedDoc = state.document?.selectParts(selectedContent.parts)?.let {
                if (state.savedDelay != 0) LyricsTimingOffset.shift(it, state.savedDelay) else it
            }
            state = state.copy(
                applied = selected,
                appliedContent = content,
                currentDocument = appliedDoc ?: state.currentDocument,
                currentMainAgent = if (appliedDoc != null) state.previewMainAgent else state.currentMainAgent,
            )
        }
    }

    fun useLocal() {
        val query = state.query ?: return
        mutate("已切回 SPW 本地歌词流程。", action = { operations.useLocal(query) }) {
            state = state.copy(applied = null, currentDocument = null)
        }
    }

    fun localLyricsSaved(path: String) {
        if (closed || state.query?.path != path) return
        // An earlier apply request must not restore its badge after a later file write.
        if (state.mutating) trackGeneration++
        state = state.copy(applied = null, currentDocument = null, mutating = false)
        resumeFollowingPlayback()
    }

    fun useAutomatic() {
        val query = state.query ?: return
        mutate("已清除手动选择，正在重新自动匹配。", action = { operations.useAutomatic(query) }) {
            state = state.copy(applied = null, currentDocument = null)
        }
    }

    fun saveDelay(reset: Boolean = false) {
        if (!state.canMutate) return
        val query = state.query ?: return
        val value = if (reset) 0 else state.delayValue ?: return invalidDelay()
        if (reset) state = state.copy(delayText = "0")
        var updatedCurrent: LyricsDocument? = null
        var updatedMainAgent = "v1"
        mutate("已保存本曲延迟：$value ms；未刷新时可切歌后再切回。", {
            operations.setDelay(query, value).also { ok ->
                if (ok) {
                    updatedCurrent = runCatching { operations.currentLyrics(query) }.getOrNull()
                    updatedMainAgent = updatedCurrent?.let { runCatching { TtmlVocalParts.mainAgent(it) }.getOrNull() } ?: "v1"
                }
            }
        }) { state = state.copy(savedDelay = value, currentDocument = updatedCurrent, currentMainAgent = updatedMainAgent) }
    }

    fun editMetadata() {
        if (state.busy) return
        val query = state.query ?: return
        val candidate = state.selected?.candidate ?: return
        val document = state.document
        val preserveDraft = state.metadataOnly
        val knownChorus = state.effectiveChorus
        val generation = searchGeneration
        state = state.copy(mutating = true, error = false, status = "正在获取在线元数据…")
        submit({ searchGeneration == generation }, {
            val base = operations.metadata(candidate)
            val chorus = knownChorus ?: runCatching { operations.chorus(query) }.getOrNull()
            if (chorus != null) base.copy(metadata = base.metadata + ("chorus" to listOf(chorus.formatRange())))
            else base
        }, { enriched ->
            state = state.copy(mutating = false, status = "在线元数据已读取。")
            operations.editMetadata(query, enriched, document, preserveDraft)
            resumeFollowingPlayback()
        }, ::mutationFailed)
    }

    private fun mutate(message: String, action: () -> Boolean, success: () -> Unit = {}) {
        if (!state.canMutate) return
        val generation = trackGeneration
        state = state.copy(mutating = true, error = false, status = "正在处理…")
        submit({ trackGeneration == generation }, action, { result ->
            state = state.copy(mutating = false)
            if (result) { success(); status(message) }
            else {
                PluginLog.warning("未能应用单曲设置，歌曲或候选可能已变化")
                status("操作未完成：当前歌曲可能已变化，请刷新当前歌曲后重试。", true)
            }
            resumeFollowingPlayback()
        }, ::mutationFailed)
    }

    private fun mutationFailed(error: Throwable) {
        state = state.copy(mutating = false)
        reportFailure(error)
        resumeFollowingPlayback()
    }

    private fun resumeFollowingPlayback() {
        if (!followAfterMutation) return
        followAfterMutation = false
        followCurrentTrack()
    }

    private fun status(message: String, error: Boolean = false) { state = state.copy(status = message, error = error) }
    private fun invalidDelay() = status("请输入 -60000 到 60000 之间的整数毫秒。", true)
    private fun reportFailure(error: Throwable) {
        PluginLog.taskFailure("手动搜索操作失败", error)
        status("操作失败：${error.message ?: "未知错误"}", true)
    }

    private fun <T> submit(current: () -> Boolean, action: () -> T, complete: (T) -> Unit, failure: (Throwable) -> Unit): Future<*>? {
        if (closed) return null
        return runCatching {
            workers.submit {
                val result = runCatching(action)
                EventQueue.invokeLater {
                    if (!closed && current()) result.onSuccess(complete).onFailure(failure)
                }
            }
        }.getOrElse {
            if (!closed && current()) failure(it)
            null
        }
    }

    // A submitted apply/save may finish after the user closes the view, as before.
    override fun close() { closed = true; trackRead?.cancel(true); inspection?.cancel(true); automatic?.cancel(true); chorusTask?.cancel(true); workers.shutdown() }
}

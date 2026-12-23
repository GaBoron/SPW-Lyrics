package dev.gaboron.spwlyrics.integration.workspace

import dev.gaboron.spwlyrics.codec.LyricsAttributionLink
import dev.gaboron.spwlyrics.diagnostics.PluginLog
import androidx.compose.runtime.*
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.integration.metadataui.MetadataLyricsView
import dev.gaboron.spwlyrics.integration.generationui.GenerationController
import dev.gaboron.spwlyrics.integration.generationui.BackgroundDraft
import java.awt.EventQueue
import java.awt.Desktop
import java.net.URI

/** Owns the host page session. Hook integration supplies readiness and navigation activation. */
internal class LyricsWorkspace(private val createSession: () -> LyricsWorkspaceSession,
    private val onFailure: (String) -> Unit,
    val generation: GenerationController,
    val currentLyricsAttributionLinks: () -> List<LyricsAttributionLink>,
) : AutoCloseable {
    var session by mutableStateOf<LyricsWorkspaceSession?>(null)
        private set
    var available = false
    var beforeOpen: () -> Unit = {}
    private var stopped = false

    fun openLyricsSource(url: String) {
        runCatching { Desktop.getDesktop().browse(URI(url)) }.onFailure {
            PluginLog.warning("打开歌词来源失败", it)
            onFailure("无法打开歌词来源：$url")
        }
    }

    fun open(page: LyricsToolPage? = null) = onEdt {
        val active = openSession() ?: return@onEdt
        active.select(page ?: active.page)
    }

    private fun openSession(): LyricsWorkspaceSession? {
        if (stopped) return null
        if (!available) {
            onFailure("歌词管理主窗口入口尚未启用，请检查类变换权限及插件启动提示。")
            return null
        }
        if (runCatching(beforeOpen).onFailure {
            PluginLog.warning("打开歌词管理失败", it)
            onFailure("歌词管理页面未能打开：${it.cause?.message ?: it.message}")
        }.isFailure) return null
        return session ?: createSession().also { session = it }
    }

    fun importSearch(query: TrackQuery, candidate: dev.gaboron.spwlyrics.domain.LyricsCandidate, document: LyricsDocument?, preserveDraft: Boolean) = onEdt {
        openSession()?.let { active ->
            active.select(LyricsToolPage.METADATA, initialize = false)
            if (active.lyricsView == MetadataLyricsView.TIMING) active.selectLyricsView(MetadataLyricsView.STRUCTURED)
            if (active.metadata.state.busy) onFailure("元数据正在读写，请完成后重试导入。")
            else active.metadata.importSearch(query, candidate, document, preserveDraft)
        }
    }

    fun searchMetadata(query: TrackQuery) = onEdt {
        openSession()?.let { active ->
            if (active.manual.state.mutating) onFailure("搜索页正在处理，请完成后重试。")
            else {
                active.select(LyricsToolPage.SEARCH, initialize = false)
                active.manual.searchMetadata(query)
            }
        }
    }

    fun openDraft(draft: BackgroundDraft) = onEdt {
        val active = session ?: openSession() ?: return@onEdt
        if (active.metadata.state.busy || active.metadata.state.onlineImport != null) {
            onFailure("请等待元数据编辑器完成当前操作。")
            return@onEdt
        }
        active.openTimingDraft(draft.audio, draft.ttml) { generation.background.opened(draft) }
    }

    fun resetTutorials() = onEdt { session?.resetTutorials() }

    fun requestLeave(action: () -> Unit): Boolean {
        val active = session ?: return false
        active.requestClose { dismiss(); action() }
        return true
    }

    fun unavailable() = onEdt {
        available = false
        beforeOpen = {}
        dismiss()
    }

    fun dismiss() {
        session?.close(); session = null
    }

    override fun close() = onEdt { stopped = true; dismiss() }
    private fun onEdt(action: () -> Unit) {
        if (EventQueue.isDispatchThread()) action() else EventQueue.invokeLater(action)
    }
}

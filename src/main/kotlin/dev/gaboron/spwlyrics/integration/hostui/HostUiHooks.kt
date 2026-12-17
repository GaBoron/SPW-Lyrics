@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)
package dev.gaboron.spwlyrics.integration.hostui

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import dev.gaboron.spwlyrics.integration.workspace.LyricsWorkspace

/** Registers a complete set or rolls it back. MethodHookParam never escapes a synchronous callback. */
internal class HostUiHooks(private val bridge: HostUiBridge, private val workspace: LyricsWorkspace) : AutoCloseable {
    private val handles = mutableListOf<AutoCloseable>()

    fun install() {
        try {
            for (key in bridge.targets.navigation() + bridge.targets.back() + bridge.targets.closeWindow()) {
                val reflected = bridge.method(key)
                handles += WorkshopApi.hookRegistrar.hookMethod(key.owner().replace('/', '.'), key.name(),
                    reflected.parameterTypes.map { it.name }, object : MethodHook(80) {
                        override fun before(call: MethodHookParam) {
                            if (bridge.replaying || workspace.session == null) return
                            // Let the host collapse its foreground lyrics sheet before leaving our page.
                            if (key == bridge.targets.back() && bridge.playerExpanded()) return
                            val receiver = call.thisObject
                            val args = call.args.copyOf()
                            call.setResult(if (key == bridge.targets.closeWindow()) Unit else null)
                            workspace.requestLeave {
                                if (key != bridge.targets.back()) bridge.replay { reflected.invoke(receiver, *args) }
                            }
                        }
                    })
            }
            val page = bridge.targets.page()
            handles += WorkshopApi.hookRegistrar.replaceComposable(page.target().owner().replace('/', '.'),
                page.target().name(), page.caller().replace('/', '.'), parameterTypes = emptyList(), priority = 80) {
                HostLyricsSurface(bridge, workspace)
            }
            val entry = bridge.targets.captionEntry()
            handles += WorkshopApi.hookRegistrar.afterComposable(entry.target().owner().replace('/', '.'),
                entry.target().name(), entry.caller().replace('/', '.'), parameterTypes = emptyList()) { bridge.Entry() }
        } catch (failure: Throwable) {
            runCatching(::close).onFailure(failure::addSuppressed)
            throw failure
        }
    }

    override fun close() {
        var failure: Throwable? = null
        handles.asReversed().toList().forEach { handle ->
            runCatching { handle.close() }.onSuccess { handles.remove(handle) }.onFailure {
                PluginLog.hostWarning("清理歌词管理 Hook 失败", it)
                if (failure == null) failure = it else failure.addSuppressed(it)
            }
        }
        failure?.let { throw it }
    }
}

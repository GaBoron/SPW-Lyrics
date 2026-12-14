@file:OptIn(com.moriafly.salt.ui.UnstableSaltUiApi::class, com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package dev.gaboron.spwlyrics.integration.hostui

import com.moriafly.salt.ui.popup.PopupMenuScope
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import dev.gaboron.spwlyrics.integration.composeui.DesktopGlyph
import dev.gaboron.spwlyrics.integration.workspace.LyricsToolPage
import dev.gaboron.spwlyrics.integration.workspace.LyricsWorkspace
import java.lang.invoke.MethodType

/** Appends actions to the host's Salt UI menu after its own builder runs. */
internal class HostPlayerMenu(
    private val targets: HostPlayerMenuDiscovery.Targets,
    loader: ClassLoader,
    private val workspace: LyricsWorkspace,
) : AutoCloseable {
    private val builder = targets.builder().let { key ->
        val signature = MethodType.fromMethodDescriptorString(key.descriptor(), loader)
        check(signature.parameterList().getOrNull(targets.scopeParameter()) == PopupMenuScope::class.java) {
            "播放器菜单未使用共享的 Salt UI 菜单类型"
        }
        Class.forName(key.owner().replace('/', '.'), false, loader)
            .getDeclaredMethod(key.name(), *signature.parameterArray()).also {
                check(it.returnType == signature.returnType() && it.trySetAccessible()) { "播放器菜单构建器不可访问" }
            }
    }
    private var handle: AutoCloseable? = null

    fun install() {
        handle = WorkshopApi.hookRegistrar.hookMethod(builder.declaringClass.name, builder.name,
            builder.parameterTypes.map { it.name }, object : MethodHook(50) {
                override fun after(call: MethodHookParam) {
                    if (call.throwable != null || call.isOriginalSkipped) return
                    val scope = call.args[targets.scopeParameter()] as? PopupMenuScope ?: return
                    scope.lyricsToolItem("手动搜索歌词", DesktopGlyph.Search) { workspace.open(LyricsToolPage.SEARCH) }
                    scope.lyricsToolItem("编辑元数据", DesktopGlyph.Lyrics) { workspace.open(LyricsToolPage.METADATA) }
                    scope.lyricsToolItem("自动生成歌词", DesktopGlyph.Waveform) { workspace.open(LyricsToolPage.GENERATION) }
                    workspace.currentLyricsSourceUrl()?.let { url ->
                        scope.lyricsToolItem("歌词来源 · lrc.red", DesktopGlyph.Lyrics) { workspace.openLyricsSource(url) }
                    }
                }
            })
    }

    override fun close() {
        handle?.close()
        handle = null
    }
}

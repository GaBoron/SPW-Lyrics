@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.diagnostics.PluginLog
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import java.lang.classfile.ClassFile
import java.lang.classfile.Opcode
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/** Keeps SPW's lyric clock paused after its loader publishes a document and restarts the clock. */
internal class SpwLyricsReloadClock private constructor(
    internal val applyDocument: Method,
    private val emitter: Field,
    private val pause: Method,
    private val resume: Method,
) {
    internal fun afterApply(service: Any) {
        val clock = emitter.get(service)
        preservePausedLyricsClock(
            isPlaying = { WorkshopApi.playback.isPlaying() },
            pause = { pause.invoke(null, clock) },
            resume = { resume.invoke(null, clock) },
        )
    }

    companion object {
        private const val SERVICE = "com.xuncorp.voxzen.service.PlaybackService"
        private const val LYRICS_CLOCK = "com.xuncorp.voxzen.service.PlaybackLyricsClock"

        fun install(isActive: () -> Boolean): AutoCloseable? = runCatching {
            if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) return null
            val service = Class.forName(SERVICE, false, WorkshopApi.instance.javaClass.classLoader)
            // SPW 1.21.0+ delegates lyric timing to PlaybackLyricsClock, which checks playback state natively on load.
            if (hasManagedLyricsClock(service)) return null
            val target = discover(service)
            val apply = target.applyDocument
            val reported = AtomicBoolean()
            WorkshopApi.hookRegistrar.hookMethod(service.name, apply.name, apply.parameterTypes.map { it.name },
                object : MethodHook() {
                    override fun after(call: MethodHookParam) {
                        if (call.throwable != null || call.isOriginalSkipped || !isActive()) return
                        runCatching { target.afterApply(checkNotNull(call.args.firstOrNull())) }.onFailure { error ->
                            if (reported.compareAndSet(false, true)) {
                                PluginLog.hostWarning("同步宿主歌词暂停状态失败", error)
                            }
                        }
                    }
                })
        }.onFailure { PluginLog.hostWarning("当前宿主的歌词时钟补丁未接入", it) }.getOrNull()

        internal fun hasManagedLyricsClock(service: Class<*>): Boolean =
            service.declaredFields.any { !Modifier.isStatic(it.modifiers) && it.type.name == LYRICS_CLOCK }

        internal fun discover(service: Class<*>): SpwLyricsReloadClock {
            val emitter = service.getDeclaredField("lyricsEmitter").also { check(it.trySetAccessible()) }
            val emitterType = emitter.type
            val apply = service.declaredMethods.single { method ->
                method.name == "lyricsLoader\$lambda\$0" && Modifier.isStatic(method.modifiers) &&
                    method.parameterCount == 3 && method.parameterTypes[0] == service &&
                    method.parameterTypes[1] == String::class.java && method.returnType == Unit::class.java
            }

            val owner = service.name.replace('.', '/')
            val emitterOwner = emitterType.name.replace('.', '/')
            val clockActionType = "(${emitterType.descriptorString()})V"
            val clockCalls = { call: InvokeInstruction ->
                call.opcode() == Opcode.INVOKESTATIC && call.owner().asInternalName() == emitterOwner &&
                    call.type().equalsString(clockActionType)
            }
            val resumeCall = calls(service, owner, apply.name).single(clockCalls)
            // The loader calls the same clock action as the playing branch. Resolve the other
            // action from the host's pause branch so obfuscated emitter names need no lookup table.
            val stateCalls = calls(service, "$owner\$onPlayerSet\$1", "onIsPlayingChanged").filter(clockCalls)
            val resumeName = resumeCall.name().stringValue()
            check(
                stateCalls.size == 2 && stateCalls.first().name().equalsString(resumeName) &&
                    !stateCalls.last().name().equalsString(resumeName),
            )
            fun action(call: InvokeInstruction): Method = emitterType
                .getDeclaredMethod(call.name().stringValue(), emitterType)
                .also { check(it.trySetAccessible()) }
            return SpwLyricsReloadClock(apply, emitter, action(stateCalls.last()), action(resumeCall))
        }

        private fun calls(service: Class<*>, owner: String, method: String): List<InvokeInstruction> {
            val bytes = checkNotNull(service.getResourceAsStream("/$owner.class")).use { it.readAllBytes() }
            return ClassFile.of().parse(bytes).methods().single { it.methodName().equalsString(method) }
                .code().orElseThrow().filterIsInstance<InvokeInstruction>()
        }
    }
}

internal fun preservePausedLyricsClock(isPlaying: () -> Boolean, pause: () -> Unit, resume: () -> Unit) {
    if (isPlaying()) return
    pause()
    // A play event can start the clock between reading the state and applying the pause.
    if (isPlaying()) resume()
}

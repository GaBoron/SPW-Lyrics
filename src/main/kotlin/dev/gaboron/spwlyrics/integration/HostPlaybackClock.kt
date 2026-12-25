package dev.gaboron.spwlyrics.integration

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Shared reflective access to SPW's lyric renderer clock and playback speed. */
internal class HostPlaybackClock {
    internal data class Reading(val positionMs: Long, val playbackSpeed: Float)
    private data class Access(
        val controller: Any,
        val service: Any,
        val position: Method,
        val rate: Method,
        val changeRate: Method,
    )

    @Volatile private var access: Access? = null

    fun readRequired(): Reading {
        val prepared = access ?: discover().also { access = it }
        val position = (prepared.position.invoke(null, prepared.service) as Number).toLong()
        val rate = (prepared.rate.invoke(prepared.controller) as Number).toFloat()
        return Reading(position, rate)
    }

    fun readOrNull(): Reading? = runCatching {
        readRequired().takeIf { it.positionMs >= 0 && it.playbackSpeed.isFinite() && it.playbackSpeed > 0f }
    }.getOrNull()

    fun setRate(value: Float) {
        val prepared = access ?: discover().also { access = it }
        prepared.changeRate.invoke(prepared.controller, value)
    }

    private fun discover(): Access = try {
        val type = Class.forName("com.xuncorp.voxzen.service.PlaybackController")
        val controller = type.getField("INSTANCE").get(null)
        val serviceField = type.declaredFields.single {
            Modifier.isStatic(it.modifiers) && it.type.name == "com.xuncorp.voxzen.service.PlaybackService"
        }
        check(serviceField.trySetAccessible())
        val service = checkNotNull(serviceField.get(null))
        // Use the same position source as the host's lyrics clock (1.21+) or legacy lyrics emitter.
        val position = service.javaClass.declaredMethods.single { method ->
            Modifier.isStatic(method.modifiers) &&
                (method.name.startsWith("lyricsClock\$lambda\$") || method.name.startsWith("lyricsEmitter\$lambda\$")) &&
                method.returnType == Long::class.javaPrimitiveType &&
                method.parameterTypes.contentEquals(arrayOf(service.javaClass))
        }.also { check(it.trySetAccessible()) }
        Access(
            controller = controller,
            service = service,
            position = position,
            rate = type.getMethod("getPlaybackSpeed"),
            changeRate = type.getMethod("changeSpeed", Float::class.javaPrimitiveType),
        )
    } catch (error: Exception) {
        throw IllegalStateException("当前 SPW 版本的打轴时钟或倍速接口不可用，请更新宿主或反馈版本信息。", error)
    }
}

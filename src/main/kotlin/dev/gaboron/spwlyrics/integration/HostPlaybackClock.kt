package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.spwhooks.SpwHooks
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.lang.reflect.Method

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
        val hooks = SpwHooks(WorkshopApi::class.java.classLoader)
        val controller = hooks.resolve(SpwHooks.PLAYBACK).getField("INSTANCE").get(null)
        val service = checkNotNull(hooks.resolve(SpwHooks.SERVICE_FIELD).get(null))
        val position = hooks.resolve(SpwHooks.LYRICS_CLOCK)
        Access(
            controller = controller,
            service = service,
            position = position,
            rate = hooks.resolve(SpwHooks.SPEED),
            changeRate = hooks.resolve(SpwHooks.CHANGE_SPEED),
        )
    } catch (error: Exception) {
        throw IllegalStateException("当前 SPW 版本的打轴时钟或倍速接口不可用，请更新宿主或反馈版本信息。", error)
    }
}

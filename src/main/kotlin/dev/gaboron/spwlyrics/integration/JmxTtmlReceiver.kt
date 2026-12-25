package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.application.NativeTtmlReceiver
import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.codec.SpwLyricsEncoder
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicLong
import javax.management.MBeanServer
import javax.management.MBeanServerDelegate
import javax.management.MBeanServerNotification
import javax.management.NotificationListener

/** Protocol 1 uses JDK types only, across the two plugins' isolated PF4J class loaders. */
internal class JmxTtmlReceiver(
    private val server: MBeanServer = ManagementFactory.getPlatformMBeanServer(),
    private val external: ExternalPlaybackClient = ExternalPlaybackClient(),
) : NativeTtmlReceiver {
    private val footer = JmxLyricsFooter(server)
    private data class ReceiverState(val external: String?, val footer: Boolean, val generation: Long)
    private val generation = AtomicLong()
    private val listener = NotificationListener { notification, _ ->
        if (notification is MBeanServerNotification && notification.mBeanName == JmxLyricsFooter.NAME) {
            generation.incrementAndGet()
        }
    }
    private var listening = false

    override fun state(): Any? {
        if (!listening) {
            server.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, listener, null, null)
            listening = true
        }
        val playback = external.snapshot()?.identity
        val hasFooter = footer.active()
        return if (playback != null || hasFooter) ReceiverState(playback, hasFooter, generation.get()) else null
    }

    override fun updateFooter(query: TrackQuery, document: LyricsDocument?) = footer.update(query, document)

    // Consumers now read TTML and structured lyrics via CurrentLyricsBridge instead of TTML push.
    override fun submit(query: TrackQuery, rawTtml: String, offsetMs: Long): Boolean = false

    override fun select(query: TrackQuery, rawTtml: String?, offsetMs: Long): Boolean = false

    override fun clear(query: TrackQuery) {
        if (query.isExternalPlayback) {
            matchingExternal(query)?.let(external::clear)
        }
    }

    override fun selectDocument(query: TrackQuery, document: LyricsDocument?, offsetMs: Int): Boolean? {
        if (!query.isExternalPlayback) return null
        val track = matchingExternal(query) ?: return false
        if (document == null) return external.clear(track)
        val empty = document.isInstrumental || document.lines.isEmpty()
        val spl = if (empty) "" else SpwLyricsEncoder.encode(document)
        val raw = document.rawTtml.takeUnless { empty }
        val sourceOffset = document.metadata[EXTERNAL_SOURCE_OFFSET]?.firstOrNull()?.toLongOrNull() ?: 0
        val offset = (offsetMs.toLong() + sourceOffset).coerceIn(-600_000, 600_000)
        return external.submit(track, if (empty) "empty" else if (raw != null) "ttml" else "lrc",
            raw ?: spl, spl, offset)
    }

    private fun matchingExternal(query: TrackQuery): ExternalPlayback? = external.snapshot()?.takeIf {
        it.sessionId == query.playbackSessionId && it.trackRevision == query.playbackTrackRevision && it.uri == query.playbackUri &&
            it.provider == query.playbackProvider && it.sourceName.canonicalName == query.playbackObjectName
    }

    override fun close() {
        if (listening) server.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, listener)
        listening = false
    }
}

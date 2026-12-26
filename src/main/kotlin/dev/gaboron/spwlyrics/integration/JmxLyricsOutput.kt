package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.application.LyricsOutputSink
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
internal class JmxLyricsOutput(
    private val server: MBeanServer = ManagementFactory.getPlatformMBeanServer(),
    private val external: ExternalPlaybackClient = ExternalPlaybackClient(),
) : LyricsOutputSink {
    private val footer = JmxLyricsFooter(server)
    private data class ConnectionState(val external: String?, val footer: Boolean, val generation: Long)
    private val generation = AtomicLong()
    private val listener = NotificationListener { notification, _ ->
        if (notification is MBeanServerNotification && notification.mBeanName == JmxLyricsFooter.NAME) {
            generation.incrementAndGet()
        }
    }
    private var listening = false

    override fun connectionState(query: TrackQuery): Any? {
        if (!listening) {
            server.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, listener, null, null)
            listening = true
        }
        val playback = if (query.isExternalPlayback) external.snapshot()?.identity else null
        val hasFooter = footer.active()
        return if (playback != null || hasFooter) ConnectionState(playback, hasFooter, generation.get()) else null
    }

    override fun updateFooter(query: TrackQuery, document: LyricsDocument?) = footer.update(query, document)

    override fun updateExternal(query: TrackQuery, document: LyricsDocument?, offsetMs: Int) {
        val track = matchingExternal(query) ?: return
        if (document == null) {
            external.clear(track)
            return
        }
        val empty = document.isInstrumental || document.lines.isEmpty()
        val spl = if (empty) "" else SpwLyricsEncoder.encode(document)
        val raw = document.rawTtml.takeUnless { empty }
        val sourceOffset = document.metadata[EXTERNAL_SOURCE_OFFSET]?.firstOrNull()?.toLongOrNull() ?: 0
        val offset = (offsetMs.toLong() + sourceOffset).coerceIn(-600_000, 600_000)
        val format = if (empty) "empty" else if (raw != null) "ttml" else "lrc"
        if (!external.submit(track, format, raw ?: spl, spl, offset)) external.clear(track)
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

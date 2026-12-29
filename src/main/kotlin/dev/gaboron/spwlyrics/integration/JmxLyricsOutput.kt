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
import javax.management.ObjectName

/** Protocol 1 uses JDK types only, across the two plugins' isolated PF4J class loaders. */
internal class JmxLyricsOutput(
    private val server: MBeanServer = ManagementFactory.getPlatformMBeanServer(),
    private val external: ExternalPlaybackClient = ExternalPlaybackClient(server),
) : LyricsOutputSink {
    private val footer = JmxLyricsFooter(server)
    private val footerGeneration = AtomicLong()
    private val externalGeneration = AtomicLong()
    @Volatile private var endpoint: ObjectName? = null
    private val listener = NotificationListener { notification, _ ->
        if (notification is MBeanServerNotification) {
            when (notification.mBeanName) {
                JmxLyricsFooter.NAME -> footerGeneration.incrementAndGet()
                endpoint -> externalGeneration.incrementAndGet()
            }
        }
    }
    private var listening = false

    @Synchronized private fun listen() {
        if (!listening) {
            server.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, listener, null, null)
            listening = true
        }
    }

    override fun externalConnection(query: TrackQuery): Long? {
        endpoint = ObjectName(query.playbackObjectName)
        listen()
        val generation = externalGeneration.get()
        return generation.takeIf { server.isRegistered(endpoint) }
    }

    override fun footerConnection(query: TrackQuery): Long? {
        listen()
        val generation = footerGeneration.get()
        return generation.takeIf { footer.active() }
    }

    override fun footerFields(document: LyricsDocument?) = footer.fields(document)

    override fun updateFooter(query: TrackQuery, fields: List<Pair<String, String>>) = footer.update(query, fields)

    override fun updateExternal(query: TrackQuery, document: LyricsDocument?, offsetMs: Int): Boolean {
        if (document == null) return external.clear(query)
        val track = external.snapshot()?.takeIf { it.matches(query) } ?: return false
        val empty = document.isInstrumental || document.lines.isEmpty()
        val spl = if (empty) "" else SpwLyricsEncoder.encode(document)
        val raw = document.rawTtml.takeUnless { empty }
        val sourceOffset = document.metadata[EXTERNAL_SOURCE_OFFSET]?.firstOrNull()?.toLongOrNull() ?: 0
        val offset = (offsetMs.toLong() + sourceOffset).coerceIn(-600_000, 600_000)
        val format = if (empty) "empty" else if (raw != null) "ttml" else "lrc"
        return external.submit(track, format, raw ?: spl, spl, offset)
    }

    @Synchronized override fun close() {
        if (listening) server.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, listener)
        listening = false
    }
}

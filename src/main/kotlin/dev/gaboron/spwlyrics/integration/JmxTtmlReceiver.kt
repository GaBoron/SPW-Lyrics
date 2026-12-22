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
import javax.management.ObjectName

/** Protocol 1 uses JDK types only, across the two plugins' isolated PF4J class loaders. */
internal class JmxTtmlReceiver(
    private val server: MBeanServer = ManagementFactory.getPlatformMBeanServer(),
    private val external: ExternalPlaybackClient = ExternalPlaybackClient(),
) : NativeTtmlReceiver {
    private val footer = JmxLyricsFooter(server)
    private data class ReceiverState(val external: String?, val native: Boolean, val footer: Boolean, val generation: Long)
    private val generation = AtomicLong()
    private val listener = NotificationListener { notification, _ ->
        if (notification is MBeanServerNotification &&
            (notification.mBeanName == NAME || notification.mBeanName == JmxLyricsFooter.NAME)) generation.incrementAndGet()
    }
    private var listening = false

    override fun state(): Any? {
        if (!listening) {
            server.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, listener, null, null)
            listening = true
        }
        val playback = external.snapshot()?.identity
        val native = nativeActive()
        val hasFooter = footer.active()
        return if (playback != null || native || hasFooter) ReceiverState(playback, native, hasFooter, generation.get()) else null
    }

    private fun nativeActive(): Boolean = runCatching {
        server.isRegistered(NAME) && server.getAttribute(NAME, "ProtocolVersion") == 1 &&
            server.getAttribute(NAME, "Active") == true
    }.getOrDefault(false)

    override fun updateFooter(query: TrackQuery, document: LyricsDocument?) = footer.update(query, document)

    override fun submit(query: TrackQuery, rawTtml: String, offsetMs: Long): Boolean =
        ((query.path.isNotBlank() || query.trackId.isNotBlank()) && nativeActive() && server.invoke(
            NAME, "submitTtml", arrayOf<Any>(query.trackId, query.path, rawTtml, offsetMs),
            arrayOf("java.lang.String", "java.lang.String", "java.lang.String", "long"),
        ) == true).also {
            if (it) dev.gaboron.spwlyrics.telemetry.Telemetry.use(dev.gaboron.spwlyrics.telemetry.TelemetryFeature.AMLL_INTEROP)
        }

    override fun select(query: TrackQuery, rawTtml: String?, offsetMs: Long): Boolean {
        if ((query.path.isBlank() && query.trackId.isBlank()) || !nativeActive()) return false
        // The optional selection operation preserves protocol-1 compatibility with older receivers.
        if (server.getMBeanInfo(NAME).operations.any { it.name == "selectLyrics" }) return (server.invoke(
            NAME, "selectLyrics", arrayOf<Any>(query.trackId, query.path, rawTtml.orEmpty(), offsetMs),
            arrayOf("java.lang.String", "java.lang.String", "java.lang.String", "long"),
        ) == true).also {
            if (it) dev.gaboron.spwlyrics.telemetry.Telemetry.use(dev.gaboron.spwlyrics.telemetry.TelemetryFeature.AMLL_INTEROP)
        }
        return rawTtml != null && submit(query, rawTtml, offsetMs)
    }

    override fun clear(query: TrackQuery) {
        if (query.isExternalPlayback) {
            matchingExternal(query)?.let(external::clear)
            return
        }
        if ((query.path.isNotBlank() || query.trackId.isNotBlank()) && nativeActive()) server.invoke(
            NAME, "clearTtml", arrayOf(query.trackId, query.path),
            arrayOf("java.lang.String", "java.lang.String"),
        )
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

    private companion object {
        val NAME = ObjectName("io.github.gaboron.amllspw:type=TtmlReceiver,version=1")
    }
}

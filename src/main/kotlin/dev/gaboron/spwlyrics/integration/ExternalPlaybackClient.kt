package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.domain.TrackQuery
import java.lang.management.ManagementFactory
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.openmbean.CompositeData

/** JDK-only process-local contract, shared by independently loaded playback plugins. */
internal class ExternalPlaybackClient(
    private val server: MBeanServer = ManagementFactory.getPlatformMBeanServer(),
) {

    fun snapshot(): ExternalPlayback? = runCatching { snapshotForOutput(null) }.getOrNull()

    // A failed read of the selected publisher is not evidence that playback stopped.
    fun snapshotForOutput(endpoint: String?): ExternalPlayback? =
        server.queryNames(SOURCES, null).mapNotNull { name ->
            if (name.canonicalName == endpoint) read(name) else runCatching { read(name) }.getOrNull()
        }.maxWithOrNull(compareBy<ExternalPlayback> { it.activatedAtNanos }.thenBy { it.sourceName.canonicalName })

    private fun read(name: ObjectName): ExternalPlayback? {
        if (server.getAttribute(name, "ProtocolVersion") != 1) return null
        val value = server.getAttribute(name, "Snapshot") as? CompositeData ?: return null
        if (value["active"] != true) return null
        val updated = value.number("updatedAtNanos")
        if (updated != 0L && System.nanoTime() - updated !in 0..15_000_000_000L) return null
        return ExternalPlayback(
            sourceName = name, activatedAtNanos = value.number("activatedAtNanos"),
            recordingIds = recordingIds(if (value.containsKey("recordingIds")) value["recordingIds"] else null),
            provider = value.text("provider"), sessionId = value.text("sessionId"),
            revision = value.number("revision"), trackRevision = value.number("trackRevision"),
            uri = value.text("uri"), title = value.text("title"), artist = value.text("artist"),
            album = value.text("album"), coverUrl = value.text("coverUrl"),
            durationMs = value.number("durationMs").coerceAtLeast(0),
            positionMs = value.number("positionMs").coerceAtLeast(0),
            sampledAtNanos = value.number("sampledAtNanos"), playing = value["playing"] == true,
            volumePercent = value.number("volumePercent").coerceIn(0, 100).toInt(),
            playbackSpeed = (if (value.containsKey("playbackSpeed")) value["playbackSpeed"] as? Number else null)
                ?.toDouble()?.takeIf { it.isFinite() && it in .1..8.0 } ?: 1.0,
        ).takeIf { it.provider.isNotBlank() && it.sessionId.isNotBlank() && it.uri.isNotBlank() }
    }

    fun sourceLyrics(track: ExternalPlayback): ExternalLyrics? = runCatching {
        val value = server.getAttribute(track.sourceName, "SourceLyrics") as? CompositeData ?: return null
        if (value.text("sessionId") != track.sessionId || value.number("trackRevision") != track.trackRevision ||
            value.text("uri") != track.uri) return null
        ExternalLyrics(value.text("format"), value.text("content"), value.text("spl"),
            value.number("offsetMs"), value.number("revision"))
    }.getOrNull()

    fun submit(track: ExternalPlayback, format: String, content: String, spl: String, offsetMs: Long): Boolean = runCatching {
        if (snapshot()?.identity != track.identity) return false
        server.invoke(track.sourceName, "submitLyrics", arrayOf<Any>(track.sessionId, track.trackRevision, track.uri, format, content, spl, offsetMs),
            arrayOf("java.lang.String", "long", "java.lang.String", "java.lang.String", "java.lang.String", "java.lang.String", "long")) == true
    }.getOrDefault(false)

    // Another publisher may now own playback. Only clear the original endpoint and identity.
    fun clear(query: TrackQuery): Boolean {
        val name = ObjectName(query.playbackObjectName)
        if (!SOURCES.apply(name) || !server.isRegistered(name)) return true
        val track = read(name) ?: return true
        if (!track.matches(query)) return true
        return server.invoke(name, "clearLyrics", arrayOf<Any>(track.sessionId, track.trackRevision, track.uri),
            arrayOf("java.lang.String", "long", "java.lang.String")) == true
    }

    private companion object {
        val SOURCES = ObjectName("dev.gaboron.spw:type=ExternalPlayback,version=1,*")
    }
}

internal data class ExternalPlayback(
    val sourceName: ObjectName, val activatedAtNanos: Long,
    val provider: String, val sessionId: String, val revision: Long, val trackRevision: Long,
    val uri: String, val title: String, val artist: String, val album: String, val coverUrl: String,
    val durationMs: Long, val positionMs: Long, val sampledAtNanos: Long, val playing: Boolean,
    val volumePercent: Int, val playbackSpeed: Double, val recordingIds: Map<String, String>,
) {
    val identity: String get() = listOf(sourceName.canonicalName, provider, sessionId, trackRevision.toString(), uri)
        .joinToString("") { "${it.length}:$it" }

    fun matches(query: TrackQuery): Boolean =
        sessionId == query.playbackSessionId && trackRevision == query.playbackTrackRevision &&
            uri == query.playbackUri && provider == query.playbackProvider && sourceName.canonicalName == query.playbackObjectName

    fun currentPosition(): Long {
        val elapsed = if (playing) ((System.nanoTime() - sampledAtNanos) / 1_000_000L).coerceAtLeast(0) else 0
        val position = (positionMs.toDouble() + elapsed * playbackSpeed).toLong()
        return if (durationMs > 0) position.coerceIn(0, durationMs) else position.coerceAtLeast(0)
    }
}

internal data class ExternalLyrics(val format: String, val content: String, val spl: String, val offsetMs: Long, val revision: Long)

private fun CompositeData.text(key: String): String = if (containsKey(key)) get(key) as? String ?: "" else ""
private fun CompositeData.number(key: String): Long = if (containsKey(key)) (get(key) as? Number)?.toLong() ?: 0 else 0

private val namespace = Regex("[a-zA-Z][a-zA-Z0-9_.-]{0,63}")

internal fun recordingIds(value: Any?): Map<String, String> {
    val fields = value as? Array<*> ?: return emptyMap()
    if (fields.size > 32) return emptyMap()
    val result = mutableMapOf<String, String>()
    for (field in fields) {
        if (field !is String || field.length > 320) continue
        val key = field.substringBefore('=')
        val id = field.substringAfter('=', "")
        if (!key.matches(namespace) || id.isBlank() || id.length > 255 || id.any(Char::isISOControl)) continue
        if (result.keys.any { it.equals(key, true) }) return emptyMap()
        result[key] = id
    }
    return result
}

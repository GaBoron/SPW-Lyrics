package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.application.CurrentLyricsSelection
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.TrackQuery
import java.lang.management.ManagementFactory
import java.util.concurrent.Executors
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.StandardMBean
import javax.management.openmbean.ArrayType
import javax.management.openmbean.CompositeData
import javax.management.openmbean.CompositeDataSupport
import javax.management.openmbean.CompositeType
import javax.management.openmbean.OpenType
import javax.management.openmbean.SimpleType

internal interface CurrentLyricsMBean {
    fun getProtocolVersion(): Int
    fun getActive(): Boolean
    fun getSessionId(): String
    fun getSnapshot(): CompositeData?
    fun openSearch(sessionId: String, trackRevision: Long, trackKey: String): Boolean
    fun rematch(sessionId: String, trackRevision: Long, trackKey: String): Boolean
}

/** Process-local read/action endpoint. It never owns playback, provider requests or UI state. */
internal class CurrentLyricsBridge(
    private val state: CurrentLyricsState,
    private val canOpenSearch: () -> Boolean,
    private val open: (TrackQuery, () -> Boolean) -> Unit,
    private val match: (TrackQuery, () -> Boolean) -> Unit,
    private val server: MBeanServer = ManagementFactory.getPlatformMBeanServer(),
) : CurrentLyricsMBean, AutoCloseable {
    constructor(
        current: () -> TrackQuery?,
        selection: () -> CurrentLyricsSelection?,
        original: (TrackQuery, Boolean) -> LyricsDocument?,
        canOpenSearch: () -> Boolean,
        open: (TrackQuery, () -> Boolean) -> Unit,
        match: (TrackQuery, () -> Boolean) -> Unit,
        server: MBeanServer = ManagementFactory.getPlatformMBeanServer(),
    ) : this(CurrentLyricsState(current, selection, original), canOpenSearch, open, match, server)

    private val lock = Any()
    private val actions = Executors.newSingleThreadExecutor { Thread(it, "spw-lyrics-public-actions").apply { isDaemon = true } }
    @Volatile private var closed = false
    private var registered = false
    private var cachedRevision = -1L
    private var cachedData: CompositeData? = null

    fun start() {
        synchronized(lock) {
            check(!closed && !registered)
            server.registerMBean(StandardMBean(this, CurrentLyricsMBean::class.java), NAME)
            registered = true
        }
    }

    override fun getProtocolVersion() = 1
    override fun getActive() = !closed
    override fun getSessionId() = state.sessionId

    override fun getSnapshot(): CompositeData? {
        if (closed) return null
        val snapshot = state.read()
        return synchronized(lock) {
            if (closed || snapshot == null) {
                cachedRevision = -1L
                cachedData = null
                return@synchronized null
            }
            if (cachedRevision != snapshot.revision || cachedData == null) {
                cachedRevision = snapshot.revision
                cachedData = encode(snapshot)
            }
            cachedData
        }
    }

    private fun encode(snapshot: CurrentLyricsSnapshot): CompositeData {
        val query = snapshot.query
        val fields = linkedMapOf<String, Any>(
            "sessionId" to snapshot.sessionId,
            "revision" to snapshot.revision,
            "trackRevision" to snapshot.trackRevision,
            "trackKey" to query.key,
            "trackId" to query.trackId,
            "path" to query.path,
            "title" to query.title,
            "artist" to query.artists.joinToString(" / "),
            "album" to query.album,
            "durationMs" to (query.durationMs ?: 0L),
            "playbackProvider" to query.playbackProvider,
            "playbackUri" to query.playbackUri,
            "playbackSessionId" to query.playbackSessionId,
            "playbackTrackRevision" to query.playbackTrackRevision,
            "playbackObjectName" to query.playbackObjectName,
            "origin" to snapshot.origin,
            "source" to snapshot.source,
            "sourceName" to snapshot.sourceName,
            "format" to snapshot.format,
            "ttml" to snapshot.ttml,
            "spl" to snapshot.spl,
            "lines" to encodeLines(snapshot.lines),
            "offsetMs" to snapshot.offsetMs,
            "trackOffsetMs" to snapshot.trackOffsetMs,
            "sourceOffsetMs" to snapshot.sourceOffsetMs,
            "status" to snapshot.jmxStatus,
            "updating" to snapshot.updating,
            "updatedAtNanos" to snapshot.updatedAtNanos,
            "chorusStartMs" to (snapshot.chorus?.startMs ?: -1L),
            "chorusEndMs" to (snapshot.chorus?.endMs ?: -1L),
            "chorusSource" to (snapshot.chorus?.source?.name ?: ""),
        )
        val keys = fields.keys.toTypedArray()
        val types = fields.values.map { field ->
            when (field) {
                is String -> SimpleType.STRING
                is Boolean -> SimpleType.BOOLEAN
                is Array<*> -> LINES_TYPE
                else -> SimpleType.LONG
            } as OpenType<*>
        }.toTypedArray()
        return CompositeDataSupport(CompositeType("CurrentLyricsSnapshot", "CurrentLyricsSnapshot", keys, keys, types), fields)
    }

    private fun encodeLines(lines: List<CurrentLyricsLine>): Array<CompositeData> = Array(lines.size) { index ->
        val line = lines[index]
        CompositeDataSupport(
            LINE_TYPE,
            linkedMapOf<String, Any>(
                "startMs" to line.startMs,
                "endMs" to line.endMs,
                "text" to line.text,
                "translation" to line.translation,
                "romanization" to line.romanization,
                "background" to line.background,
                "agent" to line.agent,
            ),
        )
    }

    override fun openSearch(sessionId: String, trackRevision: Long, trackKey: String): Boolean =
        dispatch(sessionId, trackRevision, trackKey, search = true)

    override fun rematch(sessionId: String, trackRevision: Long, trackKey: String): Boolean =
        dispatch(sessionId, trackRevision, trackKey, search = false)

    private fun dispatch(expectedSession: String, expectedTrack: Long, expectedKey: String, search: Boolean): Boolean {
        if (search && !runCatching(canOpenSearch).getOrDefault(false)) return false
        val expected = getSnapshot()?.takeIf {
            it["sessionId"] == expectedSession && it["trackRevision"] == expectedTrack && it["trackKey"] == expectedKey
        } ?: return false
        val query = state.currentQueryIfActive() ?: return false
        val stillCurrent = {
            getSnapshot()?.let {
                it["sessionId"] == expected["sessionId"] &&
                    it["trackRevision"] == expected["trackRevision"] &&
                    it["trackKey"] == expected["trackKey"]
            } == true
        }
        return runCatching {
            actions.execute {
                if (stillCurrent()) runCatching { if (search) open(query, stillCurrent) else match(query, stillCurrent) }
            }
            true
        }.getOrDefault(false)
    }

    override fun close() {
        synchronized(lock) {
            if (!closed) {
                closed = true
                cachedRevision = -1L
                cachedData = null
                actions.shutdownNow()
            }
            state.close()
            if (registered && runCatching { server.getAttribute(NAME, "SessionId") == state.sessionId }.getOrDefault(false)) {
                server.unregisterMBean(NAME)
            }
            registered = false
        }
    }

    companion object {
        val NAME = ObjectName("dev.gaboron.spw:type=Lyrics,version=1")
        private val LINE_KEYS = arrayOf("startMs", "endMs", "text", "translation", "romanization", "background", "agent")
        private val LINE_TYPES = arrayOf<OpenType<*>>(
            SimpleType.LONG,
            SimpleType.LONG,
            SimpleType.STRING,
            SimpleType.STRING,
            SimpleType.STRING,
            SimpleType.BOOLEAN,
            SimpleType.STRING,
        )
        private val LINE_TYPE = CompositeType("CurrentLyricsLine", "CurrentLyricsLine", LINE_KEYS, LINE_KEYS, LINE_TYPES)
        private val LINES_TYPE = ArrayType<CompositeData>(1, LINE_TYPE)
    }
}

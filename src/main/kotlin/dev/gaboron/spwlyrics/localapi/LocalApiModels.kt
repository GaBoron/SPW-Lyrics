package dev.gaboron.spwlyrics.localapi

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val LOCAL_API_PROTOCOL_VERSION = 1
internal const val LOCAL_API_HOST = "127.0.0.1"
internal const val LOCAL_API_DEFAULT_PORT = 47831
internal const val LOCAL_API_MIN_PORT = 1024
internal const val LOCAL_API_MAX_PORT = 65535

internal val LocalApiJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

@Serializable
internal data class LocalApiIdentity(
    val sessionId: String,
    val trackRevision: Long,
    val trackKey: String,
)

@Serializable
internal data class LocalApiTrack(
    val title: String,
    val artist: String,
    val artists: List<String>,
    val album: String,
    val durationMs: Long,
)

@Serializable
internal data class LocalApiPlayback(
    val state: String,
    val playing: Boolean,
    val positionMs: Long,
    val playbackRate: Double,
    val sampledAtMs: Long,
)

@Serializable
internal data class LocalApiLyrics(
    val available: Boolean,
    val status: String,
    val updating: Boolean,
    val origin: String,
    val source: String,
    val sourceName: String,
    val format: String,
    val ttml: String,
    val spl: String,
    val offsetMs: Long,
    val trackOffsetMs: Long,
    val sourceOffsetMs: Long,
)

@Serializable
internal data class LocalApiChorus(
    val startMs: Long,
    val endMs: Long,
    val source: String,
)

@Serializable
internal data class LocalApiSnapshot(
    val protocolVersion: Int = LOCAL_API_PROTOCOL_VERSION,
    val sessionId: String,
    val revision: Long,
    val trackRevision: Long,
    val active: Boolean,
    val identity: LocalApiIdentity,
    val track: LocalApiTrack?,
    val playback: LocalApiPlayback,
    val lyrics: LocalApiLyrics,
    val chorus: LocalApiChorus? = null,
    val emittedAtMs: Long,
)

@Serializable
internal data class LocalApiPlaybackEvent(
    val protocolVersion: Int = LOCAL_API_PROTOCOL_VERSION,
    val sessionId: String,
    val revision: Long,
    val trackRevision: Long,
    val trackKey: String,
    val playbackRevision: Long,
    val state: String,
    val playing: Boolean,
    val positionMs: Long,
    val playbackRate: Double,
    val durationMs: Long,
    val reason: String,
    val sampledAtMs: Long,
)

@Serializable
internal data class LocalApiError(
    val error: String,
    val message: String,
)

/**
 * Source observation supplied by the host integration layer.
 * Track paths, internal IDs, and sensitive URIs must be excluded before constructing this value.
 */
internal data class LocalApiSourceSnapshot(
    val sessionId: String,
    val revision: Long,
    val trackRevision: Long,
    val trackKey: String,
    val active: Boolean,
    val track: LocalApiTrack?,
    val lyrics: LocalApiLyrics,
    val chorus: LocalApiChorus? = null,
) {
    companion object {
        fun stopped(sessionId: String, revision: Long, trackRevision: Long): LocalApiSourceSnapshot =
            LocalApiSourceSnapshot(
                sessionId = sessionId,
                revision = revision,
                trackRevision = trackRevision,
                trackKey = "",
                active = false,
                track = null,
                lyrics = LocalApiLyrics(
                    available = false,
                    status = "unavailable",
                    updating = false,
                    origin = "",
                    source = "",
                    sourceName = "",
                    format = "",
                    ttml = "",
                    spl = "",
                    offsetMs = 0L,
                    trackOffsetMs = 0L,
                    sourceOffsetMs = 0L,
                ),
            )
    }
}

/** Lightweight playback clock sample anchored at [sampledAtNanos] (monotonic) and [sampledAtMs] (epoch). */
internal data class LocalApiPlaybackSample(
    val state: String,
    val playing: Boolean,
    val positionMs: Long,
    val playbackRate: Double,
    val durationMs: Long,
    val sampledAtMs: Long,
    val sampledAtNanos: Long,
    val explicitSeekSequence: Long = 0L,
    val reasonHint: String? = null,
) {
    fun toDto(): LocalApiPlayback = LocalApiPlayback(
        state = state,
        playing = playing,
        positionMs = positionMs,
        playbackRate = playbackRate,
        sampledAtMs = sampledAtMs,
    )

    fun extrapolateTo(nowNanos: Long): Long {
        if (!playing || state != "playing") return clamp(positionMs)
        val elapsedMs = ((nowNanos - sampledAtNanos) / 1_000_000L).coerceAtLeast(0L)
        val projected = (positionMs.toDouble() + elapsedMs * playbackRate).toLong()
        return clamp(projected)
    }

    private fun clamp(value: Long): Long =
        if (durationMs > 0L) value.coerceIn(0L, durationMs) else value.coerceAtLeast(0L)
}

internal interface LocalApiStateProvider {
    fun readSource(): LocalApiSourceSnapshot
    fun readPlayback(source: LocalApiSourceSnapshot): LocalApiPlaybackSample
}

internal sealed interface LocalApiStatus {
    data object Stopped : LocalApiStatus
    data class Running(val host: String, val port: Int) : LocalApiStatus {
        val baseUrl: String get() = "http://$host:$port"
    }
    enum class FailureKind { PORT_IN_USE, BIND_FAILED, INTERNAL_ERROR }
    data class Failed(val port: Int, val kind: FailureKind, val message: String) : LocalApiStatus
}

package dev.gaboron.spwlyrics.integration

import io.github.gaboron.spwhooks.lyrics.HostPlaybackClock

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import dev.gaboron.spwlyrics.localapi.LocalApiChorus
import dev.gaboron.spwlyrics.localapi.LocalApiLyrics
import dev.gaboron.spwlyrics.localapi.LocalApiPlaybackSample
import dev.gaboron.spwlyrics.localapi.LocalApiSourceSnapshot
import dev.gaboron.spwlyrics.localapi.LocalApiStateProvider
import dev.gaboron.spwlyrics.localapi.LocalApiTrack
import java.util.concurrent.atomic.AtomicLong

/**
 * Bridges shared CurrentLyricsState and host/external playback state into sanitized Local API v1 DTOs.
 * Callbacks only update lock-free fields so playback threads never perform I/O or lock contention.
 */
internal class LocalApiAdapter(
    private val lyricsState: CurrentLyricsState,
    private val externalPlayback: () -> ExternalPlayback?,
    private val hostPlaying: () -> Boolean,
    private val hostClock: HostPlaybackClock,
) : LocalApiStateProvider {
    @Volatile private var hostState: PlaybackExtensionPoint.State = PlaybackExtensionPoint.State.Ready
    @Volatile private var hostPlayingHint: Boolean? = null
    @Volatile private var hostPositionMs: Long = 0L
    @Volatile private var hostPositionNanos: Long = 0L
    private val hostSeekSequence = AtomicLong(0L)

    fun onHostStateChanged(state: PlaybackExtensionPoint.State) {
        hostState = state
    }

    fun onHostPlayingChanged(playing: Boolean) {
        hostPlayingHint = playing
    }

    fun onHostPositionUpdated(positionMs: Long) {
        hostPositionMs = positionMs.coerceAtLeast(0L)
        hostPositionNanos = System.nanoTime()
    }

    fun onHostSeekTo(positionMs: Long) {
        hostPositionMs = positionMs.coerceAtLeast(0L)
        hostPositionNanos = System.nanoTime()
        hostSeekSequence.incrementAndGet()
    }

    override fun readSource(): LocalApiSourceSnapshot {
        val observed = lyricsState.observe()
        val snap = observed.snapshot
            ?: return LocalApiSourceSnapshot.stopped(observed.sessionId, observed.revision, observed.trackRevision)
        val query = snap.query
        val track = LocalApiTrack(
            title = query.title,
            artist = query.artists.joinToString(" / "),
            artists = query.artists,
            album = query.album,
            durationMs = query.durationMs ?: 0L,
        )
        val lyrics = LocalApiLyrics(
            available = snap.localStatus == "ready",
            status = snap.localStatus,
            updating = snap.updating,
            origin = snap.origin,
            source = snap.source,
            sourceName = snap.sourceName,
            format = snap.format,
            ttml = snap.ttml,
            spl = snap.spl,
            offsetMs = snap.offsetMs,
            trackOffsetMs = snap.trackOffsetMs,
            sourceOffsetMs = snap.sourceOffsetMs,
        )
        val chorus = snap.chorus?.let { LocalApiChorus(it.startMs, it.endMs, it.source.name) }
        // Only expose the opaque SHA-256 trackKey; never include paths, trackId, playbackUri, or objectName.
        return LocalApiSourceSnapshot(
            sessionId = snap.sessionId,
            revision = snap.revision,
            trackRevision = snap.trackRevision,
            trackKey = query.key,
            active = true,
            track = track,
            lyrics = lyrics,
            chorus = chorus,
        )
    }

    override fun readPlayback(source: LocalApiSourceSnapshot): LocalApiPlaybackSample {
        val nowNanos = System.nanoTime()
        val nowEpochMs = System.currentTimeMillis()
        if (!source.active || source.track == null) {
            return LocalApiPlaybackSample(
                state = "stopped",
                playing = false,
                positionMs = 0L,
                playbackRate = 1.0,
                durationMs = 0L,
                sampledAtMs = nowEpochMs,
                sampledAtNanos = nowNanos,
                explicitSeekSequence = hostSeekSequence.get(),
            )
        }
        val durationMs = source.track.durationMs
        val external = externalPlayback()
        if (external != null) {
            val playing = external.playing
            return LocalApiPlaybackSample(
                state = if (playing) "playing" else "paused",
                playing = playing,
                positionMs = external.currentPosition(),
                playbackRate = external.playbackSpeed,
                durationMs = if (external.durationMs > 0L) external.durationMs else durationMs,
                sampledAtMs = nowEpochMs,
                sampledAtNanos = nowNanos,
                explicitSeekSequence = 0L,
            )
        }

        val playing = runCatching(hostPlaying).getOrElse { hostPlayingHint == true }
        val state = when {
            playing -> "playing"
            hostState == PlaybackExtensionPoint.State.Buffering -> "buffering"
            hostState == PlaybackExtensionPoint.State.Ended -> "ended"
            hostState == PlaybackExtensionPoint.State.Idle -> "stopped"
            else -> "paused"
        }
        val reading = hostClock.readOrNull()
        val rate = reading?.playbackSpeed?.toDouble() ?: 1.0
        val rawPosition = if (reading != null) {
            reading.positionMs
        } else {
            val base = hostPositionMs
            val baseNanos = hostPositionNanos
            if (playing && baseNanos > 0L) {
                val elapsedMs = ((nowNanos - baseNanos) / 1_000_000L).coerceAtLeast(0L)
                (base.toDouble() + elapsedMs * rate).toLong()
            } else {
                base
            }
        }
        val clamped = if (durationMs > 0L) rawPosition.coerceIn(0L, durationMs) else rawPosition.coerceAtLeast(0L)
        return LocalApiPlaybackSample(
            state = state,
            playing = playing,
            positionMs = clamped,
            playbackRate = rate,
            durationMs = durationMs,
            sampledAtMs = nowEpochMs,
            sampledAtNanos = nowNanos,
            explicitSeekSequence = hostSeekSequence.get(),
        )
    }
}

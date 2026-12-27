package dev.gaboron.spwlyrics.localapi

import kotlinx.serialization.encodeToString
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import kotlin.math.abs

internal enum class SseFrameKind { RETRY, SNAPSHOT, PLAYBACK, HEARTBEAT }

internal data class SseFrame(val kind: SseFrameKind, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is SseFrame && kind == other.kind && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = 31 * kind.hashCode() + bytes.contentHashCode()
}

/** Transport-agnostic sink implemented by the HTTP/SSE connection wrapper. */
internal interface SseClientSink {
    fun enqueue(frame: SseFrame): Boolean
    fun checkTimeout(nowNanos: Long): Boolean
    fun close(reason: String)
}

/** Bounded per-client frame queue with snapshot/playback coalescing and slow-client eviction. */
internal class SseBackpressureQueue(
    private val maxPendingFrames: Int = MAX_PENDING_FRAMES,
    private val maxPendingBytes: Long = MAX_PENDING_BYTES,
) {
    private val queue = ArrayDeque<SseFrame>()
    private var queuedBytes = 0L

    val size: Int get() = queue.size
    val bytes: Long get() = queuedBytes

    fun isEmpty(): Boolean = queue.isEmpty()

    /**
     * Returns false when the frame cannot fit without exceeding memory bounds, signalling that the
     * caller should disconnect the slow subscriber.
     */
    fun offer(frame: SseFrame, writing: Boolean): Boolean {
        when (frame.kind) {
            SseFrameKind.HEARTBEAT -> {
                if (writing || queue.isNotEmpty()) return true
            }
            SseFrameKind.SNAPSHOT -> {
                // A newer snapshot supersedes every unsent snapshot and playback delta.
                val iterator = queue.iterator()
                while (iterator.hasNext()) {
                    val existing = iterator.next()
                    if (existing.kind == SseFrameKind.SNAPSHOT || existing.kind == SseFrameKind.PLAYBACK) {
                        queuedBytes -= existing.bytes.size
                        iterator.remove()
                    }
                }
            }
            SseFrameKind.PLAYBACK -> {
                if (queue.peekLast()?.kind == SseFrameKind.PLAYBACK) {
                    val dropped = queue.removeLast()
                    queuedBytes -= dropped.bytes.size
                }
            }
            SseFrameKind.RETRY -> Unit
        }
        val frameSize = frame.bytes.size.toLong()
        if (queue.size >= maxPendingFrames || queuedBytes + frameSize > maxPendingBytes) {
            return false
        }
        queue.addLast(frame)
        queuedBytes += frameSize
        return true
    }

    fun poll(): SseFrame? {
        val next = queue.pollFirst() ?: return null
        queuedBytes -= next.bytes.size
        return next
    }

    fun clear() {
        queue.clear()
        queuedBytes = 0L
    }

    companion object {
        const val MAX_PENDING_FRAMES = 32
        const val MAX_PENDING_BYTES = 4L * 1024L * 1024L
    }
}

/**
 * Coordinates snapshot/playback diffing, JSON serialization, heartbeat generation, and SSE fanout.
 * It keeps no unbounded replay buffer and performs no blocking I/O.
 */
internal class LocalApiHub(
    private val stateProvider: LocalApiStateProvider,
    initialToken: String = "",
    initialTokenVersion: Long = 0L,
    private val maxClients: Int = MAX_SSE_CLIENTS,
    private val heartbeatIntervalNanos: Long = HEARTBEAT_INTERVAL_NANOS,
    private val driftThresholdMs: Long = DRIFT_THRESHOLD_MS,
    private val seekJumpThresholdMs: Long = SEEK_JUMP_THRESHOLD_MS,
    private val minSyncIntervalNanos: Long = MIN_SYNC_INTERVAL_NANOS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val epochMs: () -> Long = System::currentTimeMillis,
) {
    internal sealed interface SubscribeResult {
        data object Subscribed : SubscribeResult
        data object Unauthorized : SubscribeResult
        data object CapacityReached : SubscribeResult
        data object Closed : SubscribeResult
        data object Aborted : SubscribeResult
    }
    private data class Anchor(
        val sessionId: String,
        val revision: Long,
        val trackRevision: Long,
        val trackKey: String,
        val state: String,
        val playing: Boolean,
        val playbackRate: Double,
        val durationMs: Long,
        val positionMs: Long,
        val sampledAtNanos: Long,
        val explicitSeekSequence: Long,
    ) {
        fun extrapolateTo(nowNanos: Long): Long {
            if (!playing || state != "playing") return clamp(positionMs)
            val elapsedMs = ((nowNanos - sampledAtNanos) / 1_000_000L).coerceAtLeast(0L)
            val projected = (positionMs.toDouble() + elapsedMs * playbackRate).toLong()
            return clamp(projected)
        }

        private fun clamp(value: Long): Long =
            if (durationMs > 0L) value.coerceIn(0L, durationMs) else value.coerceAtLeast(0L)
    }

    private val lock = Any()
    private val clients = LinkedHashSet<SseClientSink>()
    private var expectedTokenBytes: ByteArray = initialToken.toByteArray(StandardCharsets.UTF_8)
    private var tokenVersion: Long = initialTokenVersion
    private var playbackRevision = 0L
    private var lastAnchor: Anchor? = null
    private var lastSyncAtNanos = Long.MIN_VALUE
    private var lastHeartbeatAtNanos = nanoTime()
    private var closed = false

    fun clientCount(): Int = synchronized(lock) { clients.size }

    fun currentTokenVersion(): Long = synchronized(lock) { tokenVersion }

    /**
     * Monotonically updates the active token under the same lock used by SSE subscription
     * registration. Older or identical versions are ignored so stale reconciles cannot roll back
     * a newly rotated token or spuriously drop subscribers.
     */
    fun rotateToken(token: String, version: Long, disconnectExisting: Boolean = true) {
        val toDisconnect = synchronized(lock) {
            if (version <= tokenVersion) return
            expectedTokenBytes = token.toByteArray(StandardCharsets.UTF_8)
            tokenVersion = version
            if (disconnectExisting) clients.toList().also { clients.clear() } else emptyList()
        }
        for (client in toDisconnect) client.close("Access token rotated")
    }

    fun authorize(authorizationHeaders: List<String>): Boolean = synchronized(lock) {
        !closed && LocalApiAuth.matches(expectedTokenBytes, authorizationHeaders)
    }

    fun currentSnapshotBytes(): ByteArray {
        val source = stateProvider.readSource()
        val playback = stateProvider.readPlayback(source)
        val snapshot = buildSnapshot(source, playback, epochMs())
        return LocalApiJson.encodeToString(snapshot).toByteArray(StandardCharsets.UTF_8)
    }

    /**
     * Atomically verifies the Bearer token and registers the SSE subscriber so a concurrent token
     * rotation can never disconnect existing clients before an old-token request registers.
     */
    fun subscribeAuthorized(authorizationHeaders: List<String>, sink: SseClientSink): SubscribeResult {
        val initial = synchronized(lock) {
            if (closed) return SubscribeResult.Closed
            if (!LocalApiAuth.matches(expectedTokenBytes, authorizationHeaders)) {
                return SubscribeResult.Unauthorized
            }
            if (clients.size >= maxClients) return SubscribeResult.CapacityReached
            val wasEmpty = clients.isEmpty()
            clients.add(sink)
            val source = stateProvider.readSource()
            val playback = stateProvider.readPlayback(source)
            val snapshot = buildSnapshot(source, playback, epochMs())
            val frame = encodeSnapshotFrame(snapshot, playbackRevision)
            // Only initialize the global diff baseline for the first active subscriber;
            // advancing it while other subscribers exist would hide pending updates from them.
            if (wasEmpty || lastAnchor == null) {
                lastAnchor = anchorOf(source, playback)
            }
            frame
        }
        val accepted = sink.enqueue(RETRY_FRAME) && sink.enqueue(initial)
        if (!accepted) {
            unsubscribe(sink)
            sink.close("Initial SSE enqueue failed")
            return SubscribeResult.Aborted
        }
        return SubscribeResult.Subscribed
    }

    fun unsubscribe(sink: SseClientSink) {
        synchronized(lock) {
            clients.remove(sink)
        }
    }

    /** Evaluates current state and pushes only changed snapshots or lightweight playback deltas. */
    fun pollOnce() {
        val nowNanos = nanoTime()
        val subscribers: List<SseClientSink>
        val framesToSend = ArrayList<SseFrame>(2)
        val staleClients = ArrayList<SseClientSink>()

        synchronized(lock) {
            if (closed || clients.isEmpty()) return
            subscribers = clients.toList()
            for (client in subscribers) {
                if (client.checkTimeout(nowNanos)) staleClients.add(client)
            }
            if (staleClients.isNotEmpty()) clients.removeAll(staleClients.toSet())
            if (clients.isEmpty()) return@synchronized

            val source = stateProvider.readSource()
            val playback = stateProvider.readPlayback(source)
            val previous = lastAnchor
            val snapshotChanged = previous == null ||
                previous.sessionId != source.sessionId ||
                previous.revision != source.revision ||
                previous.trackRevision != source.trackRevision ||
                previous.trackKey != source.trackKey

            if (snapshotChanged) {
                val snapshot = buildSnapshot(source, playback, epochMs())
                val frame = encodeSnapshotFrame(snapshot, playbackRevision)
                lastAnchor = anchorOf(source, playback)
                framesToSend.add(frame)
            } else {
                val deltaReason = classifyPlaybackChange(previous, playback, nowNanos)
                if (deltaReason != null) {
                    playbackRevision++
                    val event = LocalApiPlaybackEvent(
                        sessionId = source.sessionId,
                        revision = source.revision,
                        trackRevision = source.trackRevision,
                        trackKey = source.trackKey,
                        playbackRevision = playbackRevision,
                        state = playback.state,
                        playing = playback.playing,
                        positionMs = playback.positionMs,
                        playbackRate = playback.playbackRate,
                        durationMs = source.track?.durationMs ?: 0L,
                        reason = deltaReason,
                        sampledAtMs = playback.sampledAtMs,
                    )
                    framesToSend.add(encodePlaybackFrame(event))
                    lastAnchor = anchorOf(source, playback)
                    if (deltaReason == "sync" || deltaReason == "seek") {
                        lastSyncAtNanos = nowNanos
                    }
                } else if (nowNanos - lastHeartbeatAtNanos >= heartbeatIntervalNanos) {
                    framesToSend.add(HEARTBEAT_FRAME)
                }
            }
            if (framesToSend.isNotEmpty()) {
                lastHeartbeatAtNanos = nowNanos
            }
        }

        for (stale in staleClients) {
            stale.close("SSE write timeout")
        }
        if (framesToSend.isEmpty()) return
        val activeTargets = synchronized(lock) { clients.toList() }
        val overflowed = ArrayList<SseClientSink>()
        for (client in activeTargets) {
            var ok = true
            for (frame in framesToSend) {
                if (!client.enqueue(frame)) {
                    ok = false
                    break
                }
            }
            if (!ok) overflowed.add(client)
        }
        if (overflowed.isNotEmpty()) {
            synchronized(lock) { clients.removeAll(overflowed.toSet()) }
            for (client in overflowed) client.close("Slow SSE client")
        }
    }

    fun disconnectAll(reason: String) {
        val snapshot = synchronized(lock) {
            clients.toList().also { clients.clear() }
        }
        for (client in snapshot) client.close(reason)
    }

    fun close(reason: String = "Server stopped") {
        val snapshot = synchronized(lock) {
            closed = true
            lastAnchor = null
            clients.toList().also { clients.clear() }
        }
        for (client in snapshot) client.close(reason)
    }

    private fun classifyPlaybackChange(previous: Anchor, current: LocalApiPlaybackSample, nowNanos: Long): String? {
        if (previous.playing != current.playing) return if (current.playing) "play" else "pause"
        if (previous.state != current.state) return "state"
        if (abs(previous.playbackRate - current.playbackRate) >= RATE_EPSILON) return "rate"
        if (current.explicitSeekSequence != previous.explicitSeekSequence) return "seek"
        val predicted = previous.extrapolateTo(current.sampledAtNanos)
        val drift = abs(current.positionMs - predicted)
        if (drift >= seekJumpThresholdMs) return "seek"
        if (drift >= driftThresholdMs &&
            (lastSyncAtNanos == Long.MIN_VALUE || nowNanos - lastSyncAtNanos >= minSyncIntervalNanos)
        ) {
            return "sync"
        }
        return null
    }

    private fun buildSnapshot(
        source: LocalApiSourceSnapshot,
        playback: LocalApiPlaybackSample,
        emittedAtMs: Long,
    ): LocalApiSnapshot = LocalApiSnapshot(
        sessionId = source.sessionId,
        revision = source.revision,
        trackRevision = source.trackRevision,
        active = source.active,
        identity = LocalApiIdentity(
            sessionId = source.sessionId,
            trackRevision = source.trackRevision,
            trackKey = source.trackKey,
        ),
        track = source.track,
        playback = playback.toDto(),
        lyrics = source.lyrics,
        emittedAtMs = emittedAtMs,
    )

    private fun anchorOf(source: LocalApiSourceSnapshot, playback: LocalApiPlaybackSample): Anchor = Anchor(
        sessionId = source.sessionId,
        revision = source.revision,
        trackRevision = source.trackRevision,
        trackKey = source.trackKey,
        state = playback.state,
        playing = playback.playing,
        playbackRate = playback.playbackRate,
        durationMs = source.track?.durationMs ?: 0L,
        positionMs = playback.positionMs,
        sampledAtNanos = playback.sampledAtNanos,
        explicitSeekSequence = playback.explicitSeekSequence,
    )

    private fun encodeSnapshotFrame(snapshot: LocalApiSnapshot, pbRev: Long): SseFrame {
        val json = LocalApiJson.encodeToString(snapshot)
        val eventId = "${snapshot.sessionId}:${snapshot.revision}:$pbRev"
        val text = "id: $eventId\nevent: snapshot\ndata: $json\n\n"
        return SseFrame(SseFrameKind.SNAPSHOT, text.toByteArray(StandardCharsets.UTF_8))
    }

    private fun encodePlaybackFrame(event: LocalApiPlaybackEvent): SseFrame {
        val json = LocalApiJson.encodeToString(event)
        val eventId = "${event.sessionId}:${event.revision}:${event.playbackRevision}"
        val text = "id: $eventId\nevent: playback\ndata: $json\n\n"
        return SseFrame(SseFrameKind.PLAYBACK, text.toByteArray(StandardCharsets.UTF_8))
    }

    companion object {
        const val MAX_SSE_CLIENTS = 8
        const val HEARTBEAT_INTERVAL_NANOS = 15_000_000_000L
        const val DRIFT_THRESHOLD_MS = 250L
        const val SEEK_JUMP_THRESHOLD_MS = 500L
        const val MIN_SYNC_INTERVAL_NANOS = 500_000_000L
        const val WRITE_TIMEOUT_NANOS = 10_000_000_000L
        private const val RATE_EPSILON = 1e-4
        val RETRY_FRAME = SseFrame(SseFrameKind.RETRY, "retry: 3000\n\n".toByteArray(StandardCharsets.UTF_8))
        val HEARTBEAT_FRAME = SseFrame(SseFrameKind.HEARTBEAT, ": heartbeat\n\n".toByteArray(StandardCharsets.UTF_8))
    }
}

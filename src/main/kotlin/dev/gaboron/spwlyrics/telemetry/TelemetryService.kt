package dev.gaboron.spwlyrics.telemetry

import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.diagnostics.PluginLog
import dev.gaboron.spwlyrics.domain.LyricsSource
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.EventQueue
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

internal object Telemetry {
    @Volatile var service: TelemetryService? = null
    val active: LyricsTelemetryMetrics? get() = service?.metrics?.takeIf { it.alive }

    fun options(bits: Int) {
        runCatching { active?.options(bits) }
    }

    fun use(bits: Int) {
        runCatching { active?.use(bits) }
    }

    fun searchAuto(hit: Boolean) {
        runCatching { active?.searchAuto(hit) }
    }

    fun searchManual() {
        runCatching { active?.searchManual() }
    }

    fun sourceCall(source: LyricsSource, outcome: SourceOutcome, elapsedMs: Long, error: Throwable? = null) {
        val target = active ?: return
        val key = TelemetrySearchSource.from(source) ?: return
        runCatching { target.sourceCall(key, outcome, elapsedMs, error?.let(TelemetryNetError::classify)) }
    }

    fun parse(format: TelemetryLyricFormat, ok: Boolean, elapsedMs: Long, error: Throwable? = null) {
        val target = active ?: return
        runCatching { target.parse(format, ok, elapsedMs, error?.let(TelemetryParseError::classify)) }
    }

    fun importFile(ok: Boolean, error: Throwable? = null) {
        val target = active ?: return
        runCatching { target.importFile(ok, error?.let(TelemetryParseError::classify)) }
    }

    fun saveLyrics(format: MetadataLyricsFormat?, ok: Boolean) {
        runCatching { active?.saveLyrics(format, ok) }
    }

    fun batchItem(ok: Boolean, writeMetadata: Boolean) {
        runCatching { active?.batchItem(ok, writeMetadata) }
    }

    fun textFormat() {
        runCatching { active?.textFormat() }
    }

    fun aiStart(single: Boolean, separateVocals: Boolean) {
        runCatching { active?.aiStart(single, separateVocals) }
    }

    fun aiDevice(backend: TelemetryAiBackend, rawGpu: String?) {
        runCatching { active?.aiDevice(backend, rawGpu) }
    }

    fun aiStage(stage: AiStage, elapsedMs: Long, backend: TelemetryAiBackend = TelemetryAiBackend.UNKNOWN) {
        runCatching { active?.aiStage(stage, elapsedMs, backend) }
    }

    fun aiFinish(
        outcome: AiOutcome,
        background: Boolean = false,
        audioMs: Long = 0L,
        inferMs: Long = 0L,
        backend: TelemetryAiBackend = TelemetryAiBackend.UNKNOWN,
    ) {
        runCatching { active?.aiFinish(outcome, background, audioMs, inferMs, backend) }
    }

    fun fault(code: TelemetryFault, fallback: TelemetryFallback? = null) {
        runCatching { service?.fault(code, fallback) }
    }

    fun fallback(code: TelemetryFallback) {
        runCatching { active?.fallback(code) }
    }
}

/** Both signals arrive on the service worker, in either order. Closing the dialog is not a decision. */
internal class ConsentPrompt {
    var uiReady = false
    private var prompted = false

    fun claim(installed: Boolean, decision: Boolean?): Boolean {
        if (!installed || !uiReady || prompted || decision != null) return false
        prompted = true
        return true
    }
}

internal class TelemetryService(
    pv: String,
    sv: String,
    channel: String,
    private val store: TelemetryStorage = TelemetryStore(TelemetryStore.defaultRoot()),
    private val transport: TelemetryTransport = TelemetryTransport(),
    private val currentOptions: () -> Int = { 0 },
) : AutoCloseable {
    private val protocol = TelemetryProtocol(pv, sv, channel)
    private val worker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "spw-lyrics-telemetry").apply { isDaemon = true }
    }
    @Volatile private var dialog: PrivacyDialog? = null
    internal val hasDialog: Boolean get() = dialog != null
    private var state: TelemetryState? = null
    private var decision: Boolean? = null
    private var clearing = false
    private var sending = false
    private var startupDone = false
    private val prompt = ConsentPrompt()
    private var severe: TelemetryFault? = null
    @Volatile private var closed = false
    @Volatile private var revoked = false
    @Volatile var metrics: LyricsTelemetryMetrics? = null
        private set

    private fun reportFailure(message: String, failure: Throwable) {
        runCatching { PluginLog.hostWarning(message, failure) }
    }

    private fun submit(block: () -> Unit) {
        runCatching {
            worker.execute { runCatching(block).onFailure { reportFailure("遥测后台任务失败", it) } }
        }
    }

    internal fun checkpoint() = worker.submit { maintain() }

    fun start() {
        submit {
            decision = store.decision()
            if (decision == true) activate() else {
                clearing = decision == false
                store.purge()
                clearing = false
            }
        }
        worker.scheduleWithFixedDelay({ runCatching { maintain() } }, 30, 30, TimeUnit.SECONDS)
    }

    fun installed(elapsedMs: Long) = submit {
        if (closed) return@submit
        startupDone = true
        metrics?.let { m ->
            m.options(runCatching(currentOptions).getOrDefault(0))
            m.installed(elapsedMs)
        }
        promptIfReady()
        maintain()
    }

    fun hostReady() = submit {
        prompt.uiReady = true
        promptIfReady()
    }

    private fun promptIfReady() {
        if (!closed && prompt.claim(startupDone, decision)) show()
    }

    fun show() = submit {
        val enabled = decision == true && !revoked
        val policy = PrivacySettings.readPolicy()
        EventQueue.invokeLater {
            if (!closed) runCatching {
                val active = dialog ?: PrivacyDialog(::decide).also { dialog = it }
                active.show(enabled, policy)
            }.onFailure { reportFailure("无法显示隐私条款", it) }
        }
    }

    private fun activate() {
        if (closed || revoked) return
        val today = LocalDate.now(ZoneOffset.UTC)
        val value = try {
            store.load(today.toString())
        } catch (_: SerializationException) {
            store.purge()
            TelemetryState(today.toString())
        } catch (_: IllegalArgumentException) {
            store.purge()
            TelemetryState(today.toString())
        }
        state = value
        val session = LyricsTelemetryMetrics(value.current.snapshot())
        metrics = session
        session.options(runCatching(currentOptions).getOrDefault(0))
        roll(value, session, today)
        store.save(value)
    }

    fun decide(enable: Boolean) {
        if (closed) return
        if (!enable) {
            revoked = true
            metrics?.alive = false
            transport.cancel()
        }
        submit {
            if (!enable) {
                decision = false
                sending = false
                state = null
                metrics = null
                severe = null
                clearing = true
                clear()
            } else if (!closed && (decision != true || metrics == null)) {
                if (clearing) clear()
                store.purge()
                store.decide(true)
                decision = true
                revoked = false
                activate()
            }
        }
    }

    private fun clear() {
        clearing = !runCatching { store.revoke() }.getOrDefault(false)
    }

    fun startupFailure(code: TelemetryFault) = submit {
        if (!revoked && store.decision() == true) {
            val today = LocalDate.now(ZoneOffset.UTC)
            val s = state ?: store.load(today.toString())
            val m = metrics ?: LyricsTelemetryMetrics(s.current.snapshot())
            roll(s, m, today)
            m.fault(code, null)
            s.current = m.snapshot()
            state = s
            metrics = m
            val attempt = s.faultDay != s.current.day && System.currentTimeMillis() >= s.backoff
            if (attempt) s.faultDay = s.current.day
            store.save(s)
            if (attempt) transport.post("fault", protocol.fault(s, code).toString(), { !revoked }) { _, _ -> }
        }
    }

    fun fault(code: TelemetryFault, fallback: TelemetryFallback?) {
        val current = metrics?.takeIf { it.alive } ?: return
        current.fault(code, fallback)
        if (code.severe) submit {
            if (metrics === current && current.alive) {
                severe = code
                maintain()
            }
        }
    }

    private fun roll(s: TelemetryState, m: LyricsTelemetryMetrics, today: LocalDate) {
        val now = System.nanoTime()
        if (s.current.day < today.toString()) {
            val midnight = now - LocalTime.now(ZoneOffset.UTC).toNanoOfDay()
            val old = m.rotate(DailyMetrics(today.toString()), midnight)
            s.queue.add(PendingReport(old.day, protocol.report(s, old)))
        }
        m.tick(now)
        s.current = m.snapshot()
        s.trim(today)
    }

    private fun maintain() {
        if (clearing) return clear()
        val s = state ?: return
        val m = metrics ?: return
        if (revoked) return
        roll(s, m, LocalDate.now(ZoneOffset.UTC))
        store.save(s)
        val now = System.currentTimeMillis()
        if (closed || revoked || now < s.backoff || sending || transport.busy()) return
        val pendingFault = severe
        severe = null
        if (pendingFault != null && s.faultDay != s.current.day) {
            s.faultDay = s.current.day
            store.save(s)
            send(s, null, protocol.fault(s, pendingFault))
        } else if (startupDone) {
            val item = s.queue.firstOrNull { it.retry <= now } ?: return
            if (item.payload["id"]?.jsonPrimitive?.content != s.id) s.queue.remove(item)
            else send(s, item, item.payload)
        }
    }

    private fun send(s: TelemetryState, item: PendingReport?, body: JsonObject) {
        val json = body.toString()
        if (json.toByteArray().size > 4096) {
            if (item != null) s.queue.remove(item)
            return
        }
        sending = true
        transport.post(if (item == null) "fault" else "report", json, { !closed && !revoked }) { status, wait ->
            submit {
                if (s !== state || revoked) return@submit
                sending = false
                val now = System.currentTimeMillis()
                if (status == 429 || status == 503) s.backoff = now + wait.coerceIn(1, 86400) * 1000L
                if (item != null) {
                    val retryable = status == 0 || status == 408 || status == 429 || status >= 500
                    item.attempts++
                    if (!retryable || item.attempts >= 5) s.queue.remove(item)
                    else item.retry = maxOf(
                        s.backoff,
                        now + (60_000L shl (item.attempts - 1)) + ThreadLocalRandom.current().nextLong(30_000),
                    )
                }
                store.save(s)
            }
        }
    }

    override fun close() {
        closed = true
        metrics?.alive = false
        transport.cancel()
        val active = dialog
        dialog = null
        if (active != null) {
            if (EventQueue.isDispatchThread()) {
                runCatching { active.close() }
            } else {
                EventQueue.invokeLater { runCatching { active.close() } }
            }
        }
        submit { maintain() }
        worker.shutdown()
    }
}

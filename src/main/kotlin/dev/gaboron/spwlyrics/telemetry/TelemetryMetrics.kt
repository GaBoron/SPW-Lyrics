package dev.gaboron.spwlyrics.telemetry

import dev.gaboron.spwlyrics.application.AutomaticReplacementPolicy
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsContentMode
import dev.gaboron.spwlyrics.domain.LyricsSource
import kotlinx.serialization.Serializable
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLException

internal const val DAY_NS = 86_400_000_000_000L
internal const val MAX_COUNTER = 100_000
internal const val MAX_ERR_COUNTER = 10_000

internal object TelemetryFeature {
    const val POL_ALWAYS = 1 shl 0
    const val POL_MISSING = 1 shl 1
    const val POL_MANUAL = 1 shl 2
    const val CNT_TRANS = 1 shl 3
    const val CNT_ROMA = 1 shl 4
    // Bit 5 (formerly SRC_FIRST) is reserved and no longer emitted after removing source-first mode.
    const val MANUAL_APPLY = 1 shl 6
    const val DELAY_ADJUST = 1 shl 7
    const val META_EDIT = 1 shl 8
    const val META_SAVE = 1 shl 9
    const val META_IMPORT = 1 shl 10
    const val TIMING_MANUAL = 1 shl 11
    const val TIMING_SPECTRUM = 1 shl 12
    const val TIMING_TEXT_FMT = 1 shl 13
    const val BATCH_CACHE = 1 shl 14
    const val BATCH_WRITE = 1 shl 15
    const val AI_ALIGN = 1 shl 16
    const val AI_VOCALS = 1 shl 17
    const val AMLL_INTEROP = 1 shl 18
    const val EXT_PLAYBACK = 1 shl 19

    fun enabled(
        policy: AutomaticReplacementPolicy,
        content: LyricsContentMode,
        aiSeparate: Boolean,
    ): Int {
        var bits = when (policy) {
            AutomaticReplacementPolicy.ALWAYS -> POL_ALWAYS
            AutomaticReplacementPolicy.WHEN_LOCAL_MISSING -> POL_MISSING
            AutomaticReplacementPolicy.MANUAL_ONLY -> POL_MANUAL
        }
        if (content in setOf(
                LyricsContentMode.ROMANIZATION_TRANSLATION,
                LyricsContentMode.TRANSLATION_ROMANIZATION,
                LyricsContentMode.TRANSLATION,
            )
        ) bits = bits or CNT_TRANS
        if (content in setOf(
                LyricsContentMode.ROMANIZATION_TRANSLATION,
                LyricsContentMode.TRANSLATION_ROMANIZATION,
                LyricsContentMode.ROMANIZATION,
            )
        ) bits = bits or CNT_ROMA
        if (aiSeparate) bits = bits or AI_VOCALS
        return bits
    }
}

internal enum class TelemetrySearchSource(val key: String) {
    AMLL("amll"),
    QQ("qq"),
    LRCLIB("lrclib"),
    LUNABEAT("lunabeat"),
    KUGOU("kugou"),
    UNISON("unison"),
    NETEASE("netease"),
    SODA("soda"),
    KUWO("kuwo"),
    APPLE("apple"),
    PETITLYRICS("petitlyrics"),
    LRCSHARE("lrcshare"),
    MUSICBRAINZ("musicbrainz");

    companion object {
        fun from(source: LyricsSource): TelemetrySearchSource? = when (source) {
            LyricsSource.AMLL -> AMLL
            LyricsSource.QQ -> QQ
            LyricsSource.LRCLIB -> LRCLIB
            LyricsSource.LUNABEAT -> LUNABEAT
            LyricsSource.KUGOU -> KUGOU
            LyricsSource.UNISON -> UNISON
            LyricsSource.NETEASE -> NETEASE
            LyricsSource.SODA -> SODA
            LyricsSource.KUWO -> KUWO
            LyricsSource.APPLE -> APPLE
            LyricsSource.PETITLYRICS -> PETITLYRICS
            LyricsSource.LRCSHARE -> LRCSHARE
            LyricsSource.MUSICBRAINZ -> MUSICBRAINZ
            LyricsSource.LOCAL -> null
        }
    }
}

internal enum class TelemetryNetError(val key: String) {
    TIMEOUT("timeout"),
    TLS("tls"),
    DNS("dns"),
    CONNECT("connect"),
    HTTP_4XX("http_4xx"),
    HTTP_5XX("http_5xx"),
    OTHER("other");

    companion object {
        private val httpCode = Regex("HTTP (\\d{3})")

        fun classify(error: Throwable): TelemetryNetError {
            val causes = generateSequence(error) { it.cause }.take(12).toList()
            if (causes.any { it is SocketTimeoutException || it is TimeoutException }) return TIMEOUT
            if (causes.any { it is SSLException }) return TLS
            if (causes.any { it is UnknownHostException }) return DNS
            if (causes.any { it is ConnectException }) return CONNECT
            val status = causes.firstNotNullOfOrNull { httpCode.find(it.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull() }
            if (status != null) {
                if (status in 400..499) return HTTP_4XX
                if (status in 500..599) return HTTP_5XX
            }
            return OTHER
        }
    }
}

internal enum class TelemetryLyricFormat(val key: String) {
    TTML("ttml"),
    LRC("lrc"),
    ELRC("elrc"),
    SPL("spl"),
    QRC("qrc"),
    KRC("krc"),
    YRC("yrc"),
    SODA("soda"),
    PLAIN("plain"),
}

internal enum class TelemetryParseError(val key: String) {
    XML_INVALID("xml_invalid"),
    ENCODING("encoding"),
    SIZE_LIMIT("size_limit"),
    UNSUPPORTED_FMT("unsupported_fmt"),
    EMPTY_BODY("empty_body"),
    MALFORMED("malformed");

    companion object {
        fun classify(error: Throwable): TelemetryParseError {
            val msg = generateSequence(error) { it.cause }.take(6).mapNotNull { it.message }.joinToString(" ")
            return when {
                "编码" in msg || error is java.nio.charset.CharacterCodingException -> ENCODING
                "过大" in msg || "4 MB" in msg || "400 万" in msg -> SIZE_LIMIT
                "仅支持" in msg -> UNSUPPORTED_FMT
                "未找到歌词正文" in msg -> EMPTY_BODY
                "XML" in msg || "TTML" in msg || error is org.xml.sax.SAXException -> XML_INVALID
                else -> MALFORMED
            }
        }
    }
}

internal enum class TelemetryFault(val severe: Boolean = false) {
    startup_fail(true),
    host_ui_fail(true),
    engine_link_fail(true),
    host_menu_fail,
    model_download_fail,
    model_verify_fail,
    audio_decode_fail,
    ai_infer_fail,
    tag_save_fail,
    cache_io_fail,
    permission_denied,
}

internal enum class TelemetryFallback {
    no_dml_gpu,
    dml_unavailable,
    gpu_enum_fail,
    gpu_init_fail,
    gpu_infer_fail,
    host_cache_fallback,
}

internal enum class TelemetryAiBackend(val key: String) {
    DML("dml"),
    CPU("cpu"),
    UNKNOWN("unknown"),
}

internal object TelemetryBuckets {
    val SEARCH_MS = longArrayOf(100, 250, 500, 1000, 2000, 3500, 5000, 8000, 12000, 20000, 30000) // 12 buckets
    val PARSE_MS = longArrayOf(1, 2, 5, 10, 25, 50, 100, 250, 500) // 10 buckets
    val AI_STAGE_MS = longArrayOf(500, 1000, 2000, 5000, 10000, 20000, 40000, 60000, 120000, 240000, 480000) // 12 buckets
    // Speed multiplier edges scaled by 100: [0.25, 0.5, 1, 2, 4, 8, 16, 32] -> 9 buckets
    val AI_SPEED_X100 = longArrayOf(25, 50, 100, 200, 400, 800, 1600, 3200)

    fun bucketIndex(value: Long, edges: LongArray): Int {
        var i = 0
        while (i < edges.size && value > edges[i]) i++
        return i
    }
}

@Serializable
internal data class SourceStats(
    var n: Int = 0,
    var ok: Int = 0,
    var empty: Int = 0,
    var err: Int = 0,
    val h: IntArray = IntArray(TelemetryBuckets.SEARCH_MS.size + 1),
) {
    fun copyData() = SourceStats(n, ok, empty, err, h.copyOf())
}

@Serializable
internal data class FormatStats(
    var n: Int = 0,
    var ok: Int = 0,
) {
    fun copyData() = FormatStats(n, ok)
}

@Serializable
internal data class AiBackendStats(
    var ok: Int = 0,
    var audMs: Long = 0L,
    var infMs: Long = 0L,
    val hSep: IntArray = IntArray(TelemetryBuckets.AI_STAGE_MS.size + 1),
    val hAln: IntArray = IntArray(TelemetryBuckets.AI_STAGE_MS.size + 1),
    val hSpd: IntArray = IntArray(TelemetryBuckets.AI_SPEED_X100.size + 1),
) {
    fun copyData() = AiBackendStats(ok, audMs, infMs, hSep.copyOf(), hAln.copyOf(), hSpd.copyOf())
}

@Serializable
internal data class DailyMetrics(
    val day: String = "",
    var run: Int = 0,
    var upNanos: Long = 0L,
    var enabled: Int = 0,
    var used: Int = 0,
    var initMs: Int = 0,
    var gpu: String = "unknown",
    var backend: String = "unknown",
    // Search
    var srchAuto: Int = 0,
    var srchMan: Int = 0,
    var srchAutoHit: Int = 0,
    var srchAutoMiss: Int = 0,
    val srchSrc: MutableMap<String, SourceStats> = linkedMapOf(),
    val srchNet: MutableMap<String, Int> = linkedMapOf(),
    // Parse & import
    var parseImp: Int = 0,
    var parseImpOk: Int = 0,
    val parseFmt: MutableMap<String, FormatStats> = linkedMapOf(),
    val parseErr: MutableMap<String, Int> = linkedMapOf(),
    val parseH: IntArray = IntArray(TelemetryBuckets.PARSE_MS.size + 1),
    // Edit & batch
    var saveTtml: Int = 0,
    var saveLrc: Int = 0,
    var saveElrc: Int = 0,
    var saveSpl: Int = 0,
    var saveFail: Int = 0,
    var batchOk: Int = 0,
    var batchFail: Int = 0,
    var textFmt: Int = 0,
    // AI alignment
    var aiStart: Int = 0,
    var aiOk: Int = 0,
    var aiFail: Int = 0,
    var aiCancel: Int = 0,
    var aiSkip: Int = 0,
    var aiBg: Int = 0,
    var aiSingle: Int = 0,
    var aiBatch: Int = 0,
    var aiModelHfa: Int = 0,
    var aiModelDemucs: Int = 0,
    var aiBeDml: Int = 0,
    var aiBeCpu: Int = 0,
    val aiHDec: IntArray = IntArray(TelemetryBuckets.AI_STAGE_MS.size + 1),
    val aiByBe: MutableMap<String, AiBackendStats> = linkedMapOf(),
    // Faults & fallbacks
    val errors: MutableMap<String, Int> = linkedMapOf(),
    val fallbacks: MutableMap<String, Int> = linkedMapOf(),
) {
    fun snapshot(): DailyMetrics = DailyMetrics(
        day = day,
        run = run,
        upNanos = upNanos,
        enabled = enabled,
        used = used,
        initMs = initMs,
        gpu = gpu,
        backend = backend,
        srchAuto = srchAuto,
        srchMan = srchMan,
        srchAutoHit = srchAutoHit,
        srchAutoMiss = srchAutoMiss,
        srchSrc = srchSrc.mapValuesTo(linkedMapOf()) { it.value.copyData() },
        srchNet = LinkedHashMap(srchNet),
        parseImp = parseImp,
        parseImpOk = parseImpOk,
        parseFmt = parseFmt.mapValuesTo(linkedMapOf()) { it.value.copyData() },
        parseErr = LinkedHashMap(parseErr),
        parseH = parseH.copyOf(),
        saveTtml = saveTtml,
        saveLrc = saveLrc,
        saveElrc = saveElrc,
        saveSpl = saveSpl,
        saveFail = saveFail,
        batchOk = batchOk,
        batchFail = batchFail,
        textFmt = textFmt,
        aiStart = aiStart,
        aiOk = aiOk,
        aiFail = aiFail,
        aiCancel = aiCancel,
        aiSkip = aiSkip,
        aiBg = aiBg,
        aiSingle = aiSingle,
        aiBatch = aiBatch,
        aiModelHfa = aiModelHfa,
        aiModelDemucs = aiModelDemucs,
        aiBeDml = aiBeDml,
        aiBeCpu = aiBeCpu,
        aiHDec = aiHDec.copyOf(),
        aiByBe = aiByBe.mapValuesTo(linkedMapOf()) { it.value.copyData() },
        errors = LinkedHashMap(errors),
        fallbacks = LinkedHashMap(fallbacks),
    )
}

internal class LyricsTelemetryMetrics(
    var daily: DailyMetrics,
    private var lastNanos: Long = System.nanoTime(),
) {
    private var enabledMask = 0
    @Volatile var alive = true

    @Synchronized fun snapshot(): DailyMetrics = daily.snapshot()

    @Synchronized fun tick(now: Long) {
        val delta = now - lastNanos
        if (delta <= 0) return
        lastNanos = now
        if (delta > 65_000_000_000L) return
        daily.upNanos = (daily.upNanos + delta).coerceAtMost(DAY_NS)
    }

    @Synchronized fun rotate(next: DailyMetrics, midnight: Long): DailyMetrics {
        tick(midnight)
        val old = daily
        daily = next
        next.enabled = enabledMask
        // Do not carry over GPU/backend into days with no AI inference.
        next.gpu = "unknown"
        next.backend = "unknown"
        return old
    }

    @Synchronized fun options(bits: Int) {
        enabledMask = bits
        daily.enabled = daily.enabled or bits
    }

    @Synchronized fun use(bits: Int) {
        daily.used = daily.used or bits
    }

    @Synchronized fun installed(elapsedMs: Long) {
        daily.run = minOf(1000, daily.run + 1)
        if (daily.initMs == 0) daily.initMs = elapsedMs.coerceIn(1, 600_000).toInt()
    }

    @Synchronized fun searchAuto(hit: Boolean) {
        if (daily.srchAuto < MAX_COUNTER) daily.srchAuto++
        if (hit) {
            if (daily.srchAutoHit < MAX_COUNTER) daily.srchAutoHit++
        } else {
            if (daily.srchAutoMiss < MAX_COUNTER) daily.srchAutoMiss++
        }
    }

    @Synchronized fun searchManual() {
        if (daily.srchMan < MAX_COUNTER) daily.srchMan++
    }

    @Synchronized fun sourceCall(
        source: TelemetrySearchSource,
        outcome: SourceOutcome,
        elapsedMs: Long,
        netError: TelemetryNetError? = null,
    ) {
        val entry = daily.srchSrc.getOrPut(source.key) { SourceStats() }
        if (entry.n >= MAX_COUNTER) return
        entry.n++
        when (outcome) {
            SourceOutcome.OK -> entry.ok++
            SourceOutcome.EMPTY -> entry.empty++
            SourceOutcome.ERROR -> entry.err++
        }
        val idx = TelemetryBuckets.bucketIndex(elapsedMs.coerceAtLeast(0), TelemetryBuckets.SEARCH_MS)
        entry.h[idx]++
        if (netError != null) incrementMap(daily.srchNet, netError.key, MAX_ERR_COUNTER)
    }

    @Synchronized fun parse(format: TelemetryLyricFormat, ok: Boolean, elapsedMs: Long, error: TelemetryParseError? = null) {
        val entry = daily.parseFmt.getOrPut(format.key) { FormatStats() }
        if (entry.n < MAX_COUNTER) {
            entry.n++
            if (ok) entry.ok++
        }
        val idx = TelemetryBuckets.bucketIndex(elapsedMs.coerceAtLeast(0), TelemetryBuckets.PARSE_MS)
        if (daily.parseH[idx] < MAX_COUNTER) daily.parseH[idx]++
        if (error != null) incrementMap(daily.parseErr, error.key, MAX_ERR_COUNTER)
    }

    @Synchronized fun importFile(ok: Boolean, error: TelemetryParseError? = null) {
        if (daily.parseImp < MAX_COUNTER) daily.parseImp++
        if (ok && daily.parseImpOk < MAX_COUNTER) daily.parseImpOk++
        if (error != null) incrementMap(daily.parseErr, error.key, MAX_ERR_COUNTER)
    }

    @Synchronized fun saveLyrics(format: MetadataLyricsFormat?, ok: Boolean) {
        if (!ok) {
            if (daily.saveFail < MAX_COUNTER) daily.saveFail++
            return
        }
        daily.used = daily.used or TelemetryFeature.META_SAVE
        when (format) {
            MetadataLyricsFormat.TTML -> if (daily.saveTtml < MAX_COUNTER) daily.saveTtml++
            MetadataLyricsFormat.LRC -> if (daily.saveLrc < MAX_COUNTER) daily.saveLrc++
            MetadataLyricsFormat.ENHANCED_LRC -> if (daily.saveElrc < MAX_COUNTER) daily.saveElrc++
            MetadataLyricsFormat.SPL -> if (daily.saveSpl < MAX_COUNTER) daily.saveSpl++
            null -> Unit
        }
    }

    @Synchronized fun batchItem(ok: Boolean, writeMetadata: Boolean) {
        daily.used = daily.used or if (writeMetadata) TelemetryFeature.BATCH_WRITE else TelemetryFeature.BATCH_CACHE
        if (ok) {
            if (daily.batchOk < MAX_COUNTER) daily.batchOk++
        } else {
            if (daily.batchFail < MAX_COUNTER) daily.batchFail++
        }
    }

    @Synchronized fun textFormat() {
        daily.used = daily.used or TelemetryFeature.TIMING_TEXT_FMT
        if (daily.textFmt < MAX_COUNTER) daily.textFmt++
    }

    @Synchronized fun aiStart(single: Boolean, separateVocals: Boolean) {
        daily.used = daily.used or TelemetryFeature.AI_ALIGN
        if (separateVocals) daily.used = daily.used or TelemetryFeature.AI_VOCALS
        if (daily.aiStart < MAX_COUNTER) daily.aiStart++
        if (single) {
            if (daily.aiSingle < MAX_COUNTER) daily.aiSingle++
        } else {
            if (daily.aiBatch < MAX_COUNTER) daily.aiBatch++
        }
        if (separateVocals) {
            if (daily.aiModelDemucs < MAX_COUNTER) daily.aiModelDemucs++
        } else {
            if (daily.aiModelHfa < MAX_COUNTER) daily.aiModelHfa++
        }
    }

    @Synchronized fun aiDevice(backend: TelemetryAiBackend, rawGpu: String?) {
        if (daily.backend == "unknown" || backend == TelemetryAiBackend.DML) daily.backend = backend.key
        when (backend) {
            TelemetryAiBackend.DML -> if (daily.aiBeDml < MAX_COUNTER) daily.aiBeDml++
            TelemetryAiBackend.CPU -> if (daily.aiBeCpu < MAX_COUNTER) daily.aiBeCpu++
            TelemetryAiBackend.UNKNOWN -> Unit
        }
        if (backend == TelemetryAiBackend.DML && !rawGpu.isNullOrBlank()) {
            val normalized = normalizeGpuModel(rawGpu)
            if (normalized != "unknown") daily.gpu = normalized
        }
    }

    @Synchronized fun aiStage(stage: AiStage, elapsedMs: Long, backend: TelemetryAiBackend = TelemetryAiBackend.UNKNOWN) {
        val idx = TelemetryBuckets.bucketIndex(elapsedMs.coerceAtLeast(0), TelemetryBuckets.AI_STAGE_MS)
        if (stage == AiStage.DECODE) {
            if (daily.aiHDec[idx] < MAX_COUNTER) daily.aiHDec[idx]++
            return
        }
        if (backend != TelemetryAiBackend.DML && backend != TelemetryAiBackend.CPU) return
        val bucket = daily.aiByBe.getOrPut(backend.key) { AiBackendStats() }
        val target = if (stage == AiStage.SEPARATE) bucket.hSep else bucket.hAln
        if (target[idx] < MAX_COUNTER) target[idx]++
    }

    @Synchronized fun aiFinish(
        outcome: AiOutcome,
        background: Boolean = false,
        audioMs: Long = 0L,
        inferMs: Long = 0L,
        backend: TelemetryAiBackend = TelemetryAiBackend.UNKNOWN,
    ) {
        when (outcome) {
            AiOutcome.OK -> if (daily.aiOk < MAX_COUNTER) daily.aiOk++
            AiOutcome.FAIL -> if (daily.aiFail < MAX_COUNTER) daily.aiFail++
            AiOutcome.CANCEL -> if (daily.aiCancel < MAX_COUNTER) daily.aiCancel++
            AiOutcome.SKIP -> if (daily.aiSkip < MAX_COUNTER) daily.aiSkip++
        }
        if (background && daily.aiBg < MAX_COUNTER) daily.aiBg++
        if (outcome == AiOutcome.OK && (backend == TelemetryAiBackend.DML || backend == TelemetryAiBackend.CPU)) {
            val bucket = daily.aiByBe.getOrPut(backend.key) { AiBackendStats() }
            if (bucket.ok < MAX_COUNTER) bucket.ok++
            if (audioMs > 0L && inferMs > 0L) {
                bucket.audMs = (bucket.audMs + audioMs).coerceAtMost(86_400_000L)
                bucket.infMs = (bucket.infMs + inferMs).coerceAtMost(86_400_000L)
                val speedX100 = (audioMs * 100L) / inferMs
                val idx = TelemetryBuckets.bucketIndex(speedX100, TelemetryBuckets.AI_SPEED_X100)
                if (bucket.hSpd[idx] < MAX_COUNTER) bucket.hSpd[idx]++
            }
        }
    }

    @Synchronized fun fault(code: TelemetryFault, fallback: TelemetryFallback? = null) {
        incrementMap(daily.errors, code.name, MAX_ERR_COUNTER)
        if (fallback != null) incrementMap(daily.fallbacks, fallback.name, MAX_ERR_COUNTER)
    }

    @Synchronized fun fallback(code: TelemetryFallback) {
        incrementMap(daily.fallbacks, code.name, MAX_ERR_COUNTER)
    }

    private fun incrementMap(map: MutableMap<String, Int>, key: String, limit: Int) {
        val current = map[key] ?: 0
        if (current < limit) map[key] = current + 1
    }
}

internal enum class SourceOutcome { OK, EMPTY, ERROR }
internal enum class AiStage { DECODE, SEPARATE, ALIGN }
internal enum class AiOutcome { OK, FAIL, CANCEL, SKIP }

private val HW_ID_RE = Regex("\\b(?:PCI|VEN|DEV|SUBSYS|REV|LUID|GUID|DEVNODE|HDAUDIO|USB)[_:=\\\\/-][A-Z0-9&._-]*", RegexOption.IGNORE_CASE)
private val HEX_RE = Regex("\\b(?:0x[0-9a-f]{4,}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\b", RegexOption.IGNORE_CASE)
private val JUNK_PAREN_RE = Regex("\\(\\s*(?:TM|R|C|OEM|ES|QS)\\s*\\)", RegexOption.IGNORE_CASE)
private val TRAILING_NOISE_RE = Regex("\\s*(?:,?\\s*(?:with\\s+)?\\d+\\s*(?:GB|MB)\\s*(?:GDDR\\dX?|VRAM|HBM\\d?)?|adapter|series|graphics\\s+adapter|\\(microsoft\\s+corporation.*\\)|wddm\\s*\\d+(?:\\.\\d+)?)$", RegexOption.IGNORE_CASE)
private val PAREN_DRIVER_RE = Regex("\\s+\\([^)]*(?:directx|wddm|d3d|vulkan|rev|step|driver|luid|pci)[^)]*\\)", RegexOption.IGNORE_CASE)

internal fun normalizeGpuModel(raw: String?): String {
    if (raw.isNullOrBlank()) return "unknown"
    var value = raw.replace(Regex("[®™©]"), " ")
    value = HW_ID_RE.replace(value, " ")
    value = HEX_RE.replace(value, " ")
    value = JUNK_PAREN_RE.replace(value, " ")
    value = value.substringBefore(" | ").substringBefore(" @ ").substringBefore(';')
    value = value.replace(Regex("\\s+/\\s+.*$"), "")
    value = PAREN_DRIVER_RE.replace(value, "")
    repeat(3) {
        value = TRAILING_NOISE_RE.replace(value.trim(), "").trim().trimEnd('-', ',', '/')
    }
    value = value.replace(Regex("\\s+"), " ").trim()
    if (value.length < 3 || '\\' in value || '/' in value) return "unknown"
    return value.take(64)
}

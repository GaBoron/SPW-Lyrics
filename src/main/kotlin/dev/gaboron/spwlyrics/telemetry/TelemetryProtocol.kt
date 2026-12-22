package dev.gaboron.spwlyrics.telemetry

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class TelemetryProtocol(pv: String, sv: String, channel: String = "") {
    private val versionPattern = Regex("[0-9A-Za-z._+-]{1,32}")
    private val plugin = pv.takeIf(versionPattern::matches) ?: "unknown"
    private val host = sv.takeIf(versionPattern::matches) ?: "unknown"
    private val distribution = when (channel) {
        "Steam" -> "steam"
        "MS" -> "ms_store"
        else -> "unknown"
    }
    private val os = run {
        val osName = System.getProperty("os.name").orEmpty()
        val prefix = when {
            osName.startsWith("Windows 11") -> "win11"
            osName.startsWith("Windows 10") -> "win10"
            osName == "Linux" -> "linux"
            else -> "unknown"
        }
        val ver = System.getProperty("os.version").orEmpty()
            .takeWhile { it.isDigit() || it == '.' }
            .take(14)
        if (ver.isBlank()) prefix else "$prefix-$ver"
    }

    fun fault(state: TelemetryState, code: TelemetryFault): JsonObject = buildJsonObject {
        putCommon(state, state.current)
        put("code", code.name)
    }

    fun report(state: TelemetryState, data: DailyMetrics): JsonObject = buildJsonObject {
        putCommon(state, data)
        put("seq", 1)
        put("new", if (data.day == state.created) 1 else 0)
        put("run", data.run.coerceIn(0, 1000))
        put("up_s", (data.upNanos / 1_000_000_000L).coerceIn(0, 86400))
        put("f_on", data.enabled and 0xFFFFF)
        put("f_use", data.used and 0xFFFFF)
        if (data.initMs > 0) put("init_ms", data.initMs.coerceIn(0, 600_000))
        put("hv", 1)

        buildSearch(data)?.let { put("srch", it) }
        buildParse(data)?.let { put("parse", it) }
        buildEdit(data)?.let { put("edit", it) }
        buildAi(data)?.let { put("ai", it) }
        buildCounterMap(data.errors)?.let { put("err", it) }
        buildCounterMap(data.fallbacks)?.let { put("fb", it) }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putCommon(state: TelemetryState, data: DailyMetrics) {
        put("v", SCHEMA_VERSION)
        put("p", PROJECT_ID)
        put("id", state.id)
        put("d", data.day)
        put("pv", plugin)
        put("sv", host)
        put("ch", distribution)
        put("os", os)
        put("gpu", data.gpu)
        put("ren", data.backend)
    }

    private fun buildSearch(data: DailyMetrics): JsonObject? {
        val srcObj = buildJsonObject {
            for ((k, s) in data.srchSrc) {
                if (s.n <= 0) continue
                put(k, buildJsonObject {
                    put("n", s.n)
                    put("ok", s.ok)
                    put("empty", s.empty)
                    put("err", s.err)
                    put("h", intArrayJson(s.h))
                })
            }
        }
        val netObj = buildCounterMap(data.srchNet)
        val obj = buildJsonObject {
            if (data.srchAuto > 0) put("auto", data.srchAuto)
            if (data.srchMan > 0) put("man", data.srchMan)
            if (data.srchAutoHit > 0) put("auto_hit", data.srchAutoHit)
            if (data.srchAutoMiss > 0) put("auto_miss", data.srchAutoMiss)
            if (srcObj.isNotEmpty()) put("src", srcObj)
            if (netObj != null) put("net", netObj)
        }
        return obj.takeIf { it.isNotEmpty() }
    }

    private fun buildParse(data: DailyMetrics): JsonObject? {
        val fmtObj = buildJsonObject {
            for ((k, f) in data.parseFmt) {
                if (f.n <= 0) continue
                put(k, buildJsonObject {
                    put("n", f.n)
                    put("ok", f.ok)
                })
            }
        }
        val errObj = buildCounterMap(data.parseErr)
        val hasH = data.parseH.any { it > 0 }
        val obj = buildJsonObject {
            if (data.parseImp > 0) put("imp", data.parseImp)
            if (data.parseImpOk > 0) put("imp_ok", data.parseImpOk)
            if (fmtObj.isNotEmpty()) put("fmt", fmtObj)
            if (errObj != null) put("err", errObj)
            if (hasH) put("h", intArrayJson(data.parseH))
        }
        return obj.takeIf { it.isNotEmpty() }
    }

    private fun buildEdit(data: DailyMetrics): JsonObject? {
        val obj = buildJsonObject {
            if (data.saveTtml > 0) put("save_ttml", data.saveTtml)
            if (data.saveLrc > 0) put("save_lrc", data.saveLrc)
            if (data.saveElrc > 0) put("save_elrc", data.saveElrc)
            if (data.saveSpl > 0) put("save_spl", data.saveSpl)
            if (data.saveFail > 0) put("save_fail", data.saveFail)
            if (data.batchOk > 0) put("batch_ok", data.batchOk)
            if (data.batchFail > 0) put("batch_fail", data.batchFail)
            if (data.textFmt > 0) put("text_fmt", data.textFmt)
        }
        return obj.takeIf { it.isNotEmpty() }
    }

    private fun buildAi(data: DailyMetrics): JsonObject? {
        val byBeObj = buildJsonObject {
            for ((be, stats) in data.aiByBe) {
                if (be != "dml" && be != "cpu") continue
                val entry = buildJsonObject {
                    if (stats.ok > 0) put("ok", stats.ok)
                    if (stats.audMs > 0) put("aud_ms", stats.audMs)
                    if (stats.infMs > 0) put("inf_ms", stats.infMs)
                    if (stats.hSep.any { it > 0 }) put("h_sep", intArrayJson(stats.hSep))
                    if (stats.hAln.any { it > 0 }) put("h_aln", intArrayJson(stats.hAln))
                    if (stats.hSpd.any { it > 0 }) put("h_spd", intArrayJson(stats.hSpd))
                }
                if (entry.isNotEmpty()) put(be, entry)
            }
        }
        val obj = buildJsonObject {
            if (data.aiStart > 0) put("start", data.aiStart)
            if (data.aiOk > 0) put("ok", data.aiOk)
            if (data.aiFail > 0) put("fail", data.aiFail)
            if (data.aiCancel > 0) put("cancel", data.aiCancel)
            if (data.aiSkip > 0) put("skip", data.aiSkip)
            if (data.aiBg > 0) put("bg", data.aiBg)
            if (data.aiSingle > 0) put("single", data.aiSingle)
            if (data.aiBatch > 0) put("batch", data.aiBatch)
            if (data.aiModelHfa > 0) put("m_hfa", data.aiModelHfa)
            if (data.aiModelDemucs > 0) put("m_demucs", data.aiModelDemucs)
            if (data.aiBeDml > 0) put("be_dml", data.aiBeDml)
            if (data.aiBeCpu > 0) put("be_cpu", data.aiBeCpu)
            if (data.aiHDec.any { it > 0 }) put("h_dec", intArrayJson(data.aiHDec))
            if (byBeObj.isNotEmpty()) put("by_be", byBeObj)
        }
        return obj.takeIf { it.isNotEmpty() }
    }

    private fun buildCounterMap(map: Map<String, Int>): JsonObject? {
        val obj = buildJsonObject {
            for ((k, v) in map) if (v > 0) put(k, v)
        }
        return obj.takeIf { it.isNotEmpty() }
    }

    private fun intArrayJson(arr: IntArray): JsonArray = buildJsonArray {
        arr.forEach { add(JsonPrimitive(it)) }
    }

    companion object {
        const val PROJECT_ID = "spw-lyrics"
        const val SCHEMA_VERSION = 3
    }
}

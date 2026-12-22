package dev.gaboron.spwlyrics.regression

import dev.gaboron.spwlyrics.application.AutomaticReplacementPolicy
import dev.gaboron.spwlyrics.codec.MetadataLyricsFormat
import dev.gaboron.spwlyrics.domain.LyricsContentMode
import dev.gaboron.spwlyrics.domain.LyricsPreferences
import dev.gaboron.spwlyrics.domain.LyricsPriorityMode
import dev.gaboron.spwlyrics.telemetry.*
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

object TelemetryChecks {
    fun run() {
        consentPromptGating()
        gpuNormalization()
        protocolAndHistograms()
        storeLifecycleAndRevocation()
        serviceLifecycleAndFaultCap()
        bundledPrivacyPolicy()
    }

    private fun consentPromptGating() {
        val a = ConsentPrompt()
        check(!a.claim(installed = false, decision = null))
        check(!a.claim(installed = true, decision = null))
        a.uiReady = true
        check(a.claim(installed = true, decision = null))
        check(!a.claim(installed = true, decision = null)) { "Should only prompt once per session" }

        val b = ConsentPrompt()
        b.uiReady = true
        check(!b.claim(installed = false, decision = null))
        check(!b.claim(installed = true, decision = false))
        check(!b.claim(installed = true, decision = true))
        check(b.claim(installed = true, decision = null))
    }

    private fun gpuNormalization() {
        check(normalizeGpuModel("NVIDIA GeForce RTX 4070 Laptop GPU (WDDM 3.1)") == "NVIDIA GeForce RTX 4070 Laptop GPU")
        check(normalizeGpuModel("AMD Radeon(TM) RX 7800 XT 16GB GDDR6 PCI\\VEN_1002&DEV_747E") == "AMD Radeon RX 7800 XT")
        check(normalizeGpuModel("ab") == "unknown")
        check(normalizeGpuModel(null) == "unknown")
    }

    private fun protocolAndHistograms() {
        val state = TelemetryState("2026-12-21")
        val metrics = LyricsTelemetryMetrics(state.current, lastNanos = 0L)
        metrics.options(
            TelemetryFeature.enabled(
                AutomaticReplacementPolicy.ALWAYS,
                LyricsContentMode.ROMANIZATION_TRANSLATION,
                LyricsPreferences(mode = LyricsPriorityMode.SOURCE_FIRST),
                aiSeparate = true,
            ),
        )
        metrics.installed(320)
        metrics.tick(30_000_000_000L)
        metrics.searchAuto(hit = true)
        metrics.searchAuto(hit = false)
        metrics.searchManual()
        for (src in TelemetrySearchSource.entries) {
            metrics.sourceCall(src, SourceOutcome.OK, 180)
            metrics.sourceCall(src, SourceOutcome.EMPTY, 900)
            metrics.sourceCall(src, SourceOutcome.ERROR, 5100, TelemetryNetError.TIMEOUT)
        }
        for (fmt in TelemetryLyricFormat.entries) {
            metrics.parse(fmt, ok = true, elapsedMs = 4)
        }
        metrics.parse(TelemetryLyricFormat.TTML, ok = false, elapsedMs = 60, error = TelemetryParseError.XML_INVALID)
        metrics.importFile(ok = true)
        metrics.saveLyrics(MetadataLyricsFormat.TTML, ok = true)
        metrics.batchItem(ok = true, writeMetadata = true)
        metrics.textFormat()
        metrics.aiStart(single = true, separateVocals = true)
        metrics.aiDevice(TelemetryAiBackend.DML, "NVIDIA GeForce RTX 4060 Laptop GPU")
        metrics.aiStage(AiStage.DECODE, 600)
        metrics.aiStage(AiStage.SEPARATE, 14_000, TelemetryAiBackend.DML)
        metrics.aiStage(AiStage.ALIGN, 6_000, TelemetryAiBackend.DML)
        metrics.aiFinish(AiOutcome.OK, background = true, audioMs = 200_000, inferMs = 20_000, backend = TelemetryAiBackend.DML)
        // Same day later: CPU run must stay isolated in by_be.cpu and never pollute by_be.dml!
        metrics.aiStart(single = true, separateVocals = false)
        metrics.aiDevice(TelemetryAiBackend.CPU, null)
        metrics.aiStage(AiStage.DECODE, 500)
        metrics.aiStage(AiStage.ALIGN, 90_000, TelemetryAiBackend.CPU)
        metrics.aiFinish(AiOutcome.OK, background = false, audioMs = 100_000, inferMs = 100_000, backend = TelemetryAiBackend.CPU)
        metrics.fault(TelemetryFault.ai_infer_fail, TelemetryFallback.gpu_infer_fail)

        val proto = TelemetryProtocol("4.4.0", "1.20.0", "Steam")
        val payload = proto.report(state, metrics.snapshot())
        val raw = payload.toString()
        check(raw.toByteArray().size <= 4096) { "Payload exceeded 4096 bytes: ${raw.toByteArray().size}" }
        check(payload["v"]!!.jsonPrimitive.int == 3)
        check(payload["p"]!!.jsonPrimitive.content == "spw-lyrics")
        check(payload["ch"]!!.jsonPrimitive.content == "steam")
        check(payload["new"]!!.jsonPrimitive.int == 1)
        check(payload["up_s"]!!.jsonPrimitive.int == 30)
        check(payload["ren"]!!.jsonPrimitive.content == "dml")
        check(payload["gpu"]!!.jsonPrimitive.content == "NVIDIA GeForce RTX 4060 Laptop GPU")

        val amllSrc = payload["srch"]!!.jsonObject["src"]!!.jsonObject["amll"]!!.jsonObject
        val hSum = amllSrc["h"]!!.jsonArray.sumOf { it.jsonPrimitive.int }
        check(amllSrc["n"]!!.jsonPrimitive.int == 3 && hSum == 3)
        check(
            amllSrc["ok"]!!.jsonPrimitive.int +
                amllSrc["empty"]!!.jsonPrimitive.int +
                amllSrc["err"]!!.jsonPrimitive.int == 3,
        )

        val ai = payload["ai"]!!.jsonObject
        val byBe = ai["by_be"]!!.jsonObject
        val dml = byBe["dml"]!!.jsonObject
        val cpu = byBe["cpu"]!!.jsonObject
        check(dml["aud_ms"]!!.jsonPrimitive.content == "200000")
        check(dml["inf_ms"]!!.jsonPrimitive.content == "20000")
        check(dml["h_spd"]!!.jsonArray.size == 9)
        check(cpu["aud_ms"]!!.jsonPrimitive.content == "100000")
        check(cpu["inf_ms"]!!.jsonPrimitive.content == "100000")
        check(ai["h_dec"]!!.jsonArray.size == 12)

        // Day rollover must reset gpu/backend so days with no AI never carry over stale GPU model
        metrics.rotate(DailyMetrics("2026-12-22"), midnight = 60_000_000_000L)
        check(metrics.daily.gpu == "unknown" && metrics.daily.backend == "unknown")
    }

    private fun storeLifecycleAndRevocation() {
        val dir = Files.createTempDirectory("spw-lyrics-telemetry-test")
        try {
            val store = TelemetryStore(dir.resolve("telemetry"))
            check(store.decision() == null) { "Telemetry must default to undecided/off" }
            store.decide(true)
            check(store.decision() == true)
            val s1 = store.load("2026-12-21")
            check(UUID.fromString(s1.id).version() == 4)
            store.save(s1)
            check(store.load("2026-12-21").id == s1.id)

            // Revoke: must persist declined and remove state/install ID
            check(store.revoke())
            check(store.decision() == false)
            check(Files.notExists(dir.resolve("telemetry").resolve("state.json")))

            // Fail-closed revocation: even if writing consent.tmp fails (blocked by directory),
            // revoke() must delete consent so restart NEVER resurrects "enabled"!
            store.decide(true)
            store.save(store.load("2026-12-21"))
            check(store.decision() == true)
            val blocker = dir.resolve("telemetry").resolve("consent.tmp")
            Files.createDirectory(blocker)
            try {
                check(store.revoke())
                check(store.decision() != true) { "Restart must NEVER restore enabled consent after failed declined write" }
                check(Files.notExists(dir.resolve("telemetry").resolve("state.json")))
            } finally {
                Files.deleteIfExists(blocker)
            }

            // Re-enable generates a brand new random UUID v4
            store.decide(true)
            val s2 = store.load("2026-12-22")
            check(s2.id != s1.id && UUID.fromString(s2.id).version() == 4)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun serviceLifecycleAndFaultCap() {
        val dir = Files.createTempDirectory("spw-lyrics-telemetry-svc")
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        val transport = object : TelemetryTransport() {
            override fun post(path: String, json: String, permitted: () -> Boolean, done: (Int, Long) -> Unit) {
                if (permitted()) sent += path to json
                done(202, 0)
            }
        }
        try {
            val store = TelemetryStore(dir.resolve("telemetry"))
            val yesterday = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString()
            store.decide(true)
            store.save(TelemetryState(yesterday))

            val svc = TelemetryService("4.4.0", "1.20.0", "Steam", store, transport)
            try {
                svc.start()
                svc.installed(150)
                svc.checkpoint().get(5, TimeUnit.SECONDS)
                // Severe fault should send at most once per UTC day
                svc.fault(TelemetryFault.host_ui_fail, null)
                svc.checkpoint().get(5, TimeUnit.SECONDS)
                svc.fault(TelemetryFault.engine_link_fail, null)
                svc.checkpoint().get(5, TimeUnit.SECONDS)
                val faults = sent.count { it.first == "fault" }
                val reports = sent.count { it.first == "report" }
                check(faults == 1) { "Expected exactly 1 severe fault per UTC day, got $faults" }
                check(reports == 1) { "Expected yesterday's daily report to flush, got $reports" }

                // Revocation stops collection immediately and clears state on disk
                svc.decide(false)
                check(svc.metrics == null || svc.metrics?.alive == false)
                svc.checkpoint().get(5, TimeUnit.SECONDS)
                check(store.decision() == false)
                check(Files.notExists(dir.resolve("telemetry").resolve("state.json")))
            } finally {
                svc.close()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun bundledPrivacyPolicy() {
        val paragraphs = PrivacySettings.readPolicy()
        check(paragraphs.isNotEmpty())
        check(paragraphs.any { "可选匿名遥测" in it })
        check(paragraphs.any { "不采集" in it || "绝不采集" in it })
    }
}

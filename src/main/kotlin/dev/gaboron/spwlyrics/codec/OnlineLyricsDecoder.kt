package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.*
import dev.gaboron.spwlyrics.telemetry.Telemetry
import dev.gaboron.spwlyrics.telemetry.TelemetryLyricFormat

/** Preserve original TTML; choose a decoder from the payload rather than a provider's timing hint. */
internal object OnlineLyricsDecoder {
    fun parse(text: String, source: LyricsSource): LyricsDocument {
        val raw = text.trim()
        val started = System.nanoTime()
        val guessed = when {
            raw.contains("<tt") || raw.contains(":tt ") -> TelemetryLyricFormat.TTML
            Regex("(?m)^\\[\\d+,\\d+]").containsMatchIn(raw) -> TelemetryLyricFormat.SODA
            else -> TelemetryLyricFormat.LRC
        }
        return try {
            val doc = when (guessed) {
                TelemetryLyricFormat.TTML -> TtmlCodec().parse(text, source)
                TelemetryLyricFormat.SODA -> SodaLyricsCodec.parse(text, source)
                else -> LrcCodec.parse(text, source)
            }
            val actual = when {
                guessed != TelemetryLyricFormat.LRC -> guessed
                doc.format == LyricsFormat.PLAIN -> TelemetryLyricFormat.PLAIN
                doc.quality == LyricsQuality.KARAOKE_SYNCED -> TelemetryLyricFormat.ELRC
                else -> TelemetryLyricFormat.LRC
            }
            Telemetry.parse(actual, ok = true, elapsedMs = (System.nanoTime() - started) / 1_000_000L)
            doc
        } catch (error: Throwable) {
            Telemetry.parse(guessed, ok = false, elapsedMs = (System.nanoTime() - started) / 1_000_000L, error = error)
            throw error
        }
    }
}

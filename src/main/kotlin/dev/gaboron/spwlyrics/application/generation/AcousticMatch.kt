package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord

internal data class AcousticMatch(
    val words: List<LyricWord>,
    val pauseAfter: List<Boolean>,
    val confidence: Double,
    val readings: List<String> = emptyList(),
    val cost: Double = 0.0,
)

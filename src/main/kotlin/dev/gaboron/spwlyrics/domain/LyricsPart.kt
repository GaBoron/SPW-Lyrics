package dev.gaboron.spwlyrics.domain

import kotlinx.serialization.Serializable

@Serializable
enum class LyricsPart {
    ORIGINAL,
    TRANSLATION,
    ROMANIZATION;

    companion object {
        val ALL: Set<LyricsPart> = entries.toSet()
    }
}

internal fun LyricsDocument.availableParts(): Set<LyricsPart> = buildSet {
    for (line in lines) {
        if (line.sourceCredit) continue
        if (line.text.isNotBlank()) add(LyricsPart.ORIGINAL)
        if (!line.translation.isNullOrBlank()) add(LyricsPart.TRANSLATION)
        if (!line.romanization.isNullOrBlank()) add(LyricsPart.ROMANIZATION)
    }
}

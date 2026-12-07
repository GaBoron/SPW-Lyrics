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

internal data class LyricsPlaybackContent(
    val parts: Set<LyricsPart> = LyricsPart.ALL,
    val romanizationFirst: Boolean = false,
) {
    fun availableIn(available: Set<LyricsPart>): LyricsPlaybackContent {
        val included = parts.intersect(available)
        return LyricsPlaybackContent(included, romanizationFirst &&
            LyricsPart.ROMANIZATION in included && LyricsPart.TRANSLATION in included)
    }
}

enum class LyricsContentMode(val configValue: String, internal val content: LyricsPlaybackContent) {
    ROMANIZATION_TRANSLATION("romanization_translation", LyricsPlaybackContent(romanizationFirst = true)),
    TRANSLATION_ROMANIZATION("translation_romanization", LyricsPlaybackContent()),
    TRANSLATION("translation", LyricsPlaybackContent(setOf(LyricsPart.ORIGINAL, LyricsPart.TRANSLATION))),
    ROMANIZATION("romanization", LyricsPlaybackContent(setOf(LyricsPart.ORIGINAL, LyricsPart.ROMANIZATION))),
    ORIGINAL("original", LyricsPlaybackContent(setOf(LyricsPart.ORIGINAL)));

    companion object {
        val DEFAULT = ROMANIZATION_TRANSLATION

        fun fromConfigValue(value: String): LyricsContentMode =
            entries.firstOrNull { it.configValue == value } ?: DEFAULT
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

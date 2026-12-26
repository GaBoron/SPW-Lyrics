package dev.gaboron.spwlyrics.codec

import dev.gaboron.spwlyrics.domain.LyricLine
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsPart

/** Keep parsed lyrics and the TTML exposed to other plugins in sync. */
internal fun LyricsDocument.selectParts(parts: Set<LyricsPart>, romanizationFirst: Boolean = this.romanizationFirst): LyricsDocument {
    if (parts == LyricsPart.ALL) return if (romanizationFirst == this.romanizationFirst) this else copy(romanizationFirst = romanizationFirst)
    val selected = copy(lines = lines.selectParts(parts, romanizationFirst), rawTtml = null, romanizationFirst = romanizationFirst)
    val raw = rawTtml ?: return selected
    // Auxiliary text has no primary word timing in the parsed model. Promote it at line timing.
    if (LyricsPart.ORIGINAL !in parts) return selected.copy(rawTtml = MetadataTtmlWriter.write(selected))
    val xml = TtmlXmlDocument.parse(raw)
    TtmlSecondaryText.removeExcluded(xml, LyricsPart.TRANSLATION in parts, LyricsPart.ROMANIZATION in parts)
    return selected.copy(rawTtml = TtmlXmlDocument.write(xml))
}

internal fun List<LyricLine>.selectParts(parts: Set<LyricsPart>, romanizationFirst: Boolean = false): List<LyricLine> {
    if (parts == LyricsPart.ALL) return this
    val original = LyricsPart.ORIGINAL in parts
    val translation = LyricsPart.TRANSLATION in parts
    val romanization = LyricsPart.ROMANIZATION in parts
    return mapNotNull { line ->
        val translated = line.translation?.takeIf { translation && it.isNotBlank() }
        val romanized = line.romanization?.takeIf { romanization && it.isNotBlank() }
        val promoteRomanization = romanized != null && (romanizationFirst || translated == null)
        val text = if (promoteRomanization) romanized else translated
        when {
            original || line.sourceCredit -> line.copy(translation = translated, romanization = romanized)
            text != null -> line.copy(
                text = text,
                words = emptyList(),
                translation = translated.takeIf { promoteRomanization },
                romanization = romanized.takeUnless { promoteRomanization },
            )
            else -> null
        }
    }
}

package dev.gaboron.spwlyrics.provider

import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsQuality
import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TextNormalizer
import dev.gaboron.spwlyrics.domain.TrackQuery

/** Immutable metadata search snapshot; manual keywords rank before the playing track. */
internal class AmllSearchIndex(records: List<AmllRecord>) {
    val isEmpty: Boolean get() = entries.isEmpty()
    private val entries = records.map { record ->
        Entry(
            record,
            record.titles.flatMap(TextNormalizer::titleForms).toSet(),
            record.artists.map(TextNormalizer::compact).toSet(),
            (record.titles + record.artists + record.albums).map { searchText(it).replace(" ", "") },
        )
    }

    fun search(query: TrackQuery, keywords: String, limit: Int, manual: Boolean): List<LyricsCandidate> {
        if (limit <= 0) return emptyList()
        val text = searchText(keywords)
        val compact = text.replace(" ", "")
        val tokens = text.split(' ').filter(String::isNotBlank).distinct()
        if (manual && tokens.isEmpty()) return emptyList()
        val titles = if (manual) setOf(compact) else TextNormalizer.titleForms(query.title)
        val artists = query.artists.ifEmpty { query.albumArtists }.map(TextNormalizer::compact).filter(String::isNotEmpty)
        val ids = if (manual) emptyMap() else query.externalIds.filterValues(String::isNotBlank)
        val lookup = ids.mapKeys { canonicalPlatform(it.key) }
        // Score once per row. Expensive fuzzy comparisons only run on the shortlist.
        return entries.asSequence().mapNotNull { entry ->
            val idMatch = lookup.isNotEmpty() && entry.record.ids.any { (platform, values) ->
                lookup[canonicalPlatform(platform)]?.let { it in values } == true
            }
            val exact = titles.any { it in entry.titles }
            val partial = titles.any { title -> entry.titles.any { title in it } }
            val hits = tokens.count { token -> entry.fields.any { token in it } }
            val credit = !manual && artists.any { it in entry.artists }
            if (!idMatch && !exact && !partial && !credit && hits == 0) return@mapNotNull null
            val score = (if (idMatch) 100 else 0) +
                (if (exact) 40 else if (partial) 18 else 0) +
                (if (credit) 25 else 0) + 15 * hits / tokens.size.coerceAtLeast(1)
            entry.record to score
        }.sortedByDescending { it.second }
            .distinctBy { it.first.identity }
            .take(limit)
            .map { (record, _) -> record.candidate(if (manual) keywords else query.title, query.album, ids) }
            .toList()
    }

    private data class Entry(
        val record: AmllRecord,
        val titles: Set<String>,
        val artists: Set<String>,
        val fields: List<String>,
    )

    private companion object {
        val BRACKETS = Regex("[\\[\\]【】()（）]")
        fun searchText(value: String): String = TextNormalizer.normalize(value.replace(BRACKETS, " "))
    }
}

internal data class AmllRecord(
    val id: String,
    val titles: List<String>,
    val artists: List<String>,
    val albums: List<String>,
    val ids: Map<String, List<String>>,
    val rawLyricFile: String?,
) {
    val identity: String get() = rawLyricFile?.takeIf(String::isNotBlank) ?: id
    private val lyricUrl: String get() = rawLyricFile?.let { "${AmllProvider.RAW_BASE}/$it" }
        ?: "${AmllProvider.LEGACY_RAW_BASE}/$id.ttml"

    fun candidate(titleQuery: String, albumQuery: String, requestedIds: Map<String, String> = emptyMap()) = LyricsCandidate(
        source = LyricsSource.AMLL,
        remoteId = id,
        title = titles.maxByOrNull { TextNormalizer.titleSimilarity(titleQuery, it) }.orEmpty(),
        artists = artists,
        album = albums.maxByOrNull { TextNormalizer.similarity(albumQuery, it) }.orEmpty(),
        qualityHint = LyricsQuality.KARAOKE_SYNCED,
        externalIds = ids.entries.associate { (platform, values) ->
            val requested = requestedIds.entries.firstOrNull { canonicalPlatform(it.key) == canonicalPlatform(platform) && it.value in values }
            (requested?.key ?: platform) to (requested?.value ?: values.firstOrNull().orEmpty())
        },
        metadata = mapOf("titleAliases" to titles),
        context = mapOf("url" to lyricUrl),
    )
}

private fun canonicalPlatform(key: String) = when (val normalized = key.lowercase()) {
    "neteaseid", "neteasemusicid" -> "ncmmusicid"
    "ammusicid" -> "applemusicid"
    else -> normalized
}

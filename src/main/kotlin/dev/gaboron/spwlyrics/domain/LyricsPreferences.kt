package dev.gaboron.spwlyrics.domain

/** Immutable snapshot of enabled sources controlling search dispatch, cache reuse, and upgrades. */
data class LyricsPreferences(
    val enabledSources: Set<LyricsSource> = DEFAULT_ENABLED_SOURCES,
) {
    val sources: List<LyricsSource>
        get() = LyricsSource.entries
            .filter { it != LyricsSource.LOCAL && it in enabledSources }
            .sortedBy(LyricsQualityRanking::searchPriority)

    val key: String
        get() = enabledSources
            .filter { it != LyricsSource.LOCAL }
            .sortedBy(LyricsSource::priority)
            .joinToString(",") { it.name }

    fun isEnabled(source: LyricsSource): Boolean = source != LyricsSource.LOCAL && source in enabledSources

    companion object {
        val DEFAULT_ENABLED_SOURCES: Set<LyricsSource> = linkedSetOf(
            LyricsSource.AMLL,
            LyricsSource.QQ,
            LyricsSource.KUGOU,
            LyricsSource.NETEASE,
            LyricsSource.MUSICBRAINZ,
        )

        fun isDefaultEnabled(source: LyricsSource): Boolean = source in DEFAULT_ENABLED_SOURCES
    }
}

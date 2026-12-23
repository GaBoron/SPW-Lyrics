package dev.gaboron.spwlyrics.domain

import kotlin.math.abs

data class CandidateScore(
    val candidate: LyricsCandidate,
    val score: Double,
    val titleScore: Double,
    val artistScore: Double?,
    val albumScore: Double?,
    val durationScore: Double?,
    val versionConflict: Boolean,
    val artistConflict: Boolean = false,
    val sameRecording: Boolean = false,
    val isrcMatch: Boolean = false,
    val isrcConflict: Boolean = false,
    val platformIdMatch: Boolean = false,
    val platformIdConflict: Boolean = false,
) {
    val passesAutomaticGate: Boolean
        get() {
            if (versionConflict || isrcConflict || platformIdConflict) return false
            if (durationScore != null && durationScore < MatchEngine.MIN_DURATION) return false
            // Localized artist credits can differ even when the recording ID or ISRC matches exactly.
            if (sameRecording && titleScore >= MatchEngine.STRONG_TITLE) return true
            if (artistConflict) return false
            val titleAndArtist = titleScore >= MatchEngine.MIN_TITLE &&
                artistScore != null && artistScore >= MatchEngine.MIN_ARTIST &&
                score >= MatchEngine.MIN_TOTAL
            val titleAndAlbum = titleScore >= MatchEngine.STRONG_TITLE &&
                albumScore != null && albumScore >= MatchEngine.MIN_ALBUM &&
                score >= MatchEngine.MIN_TITLE_ALBUM_TOTAL
            val corroboratedFields = titleScore >= MatchEngine.RELAXED_TITLE &&
                artistScore != null && artistScore >= MatchEngine.STRONG_ARTIST &&
                albumScore != null && albumScore >= MatchEngine.STRONG_ALBUM &&
                score >= MatchEngine.MIN_TOTAL
            return titleAndArtist || titleAndAlbum || corroboratedFields
        }
}

data class MatchDecision(
    val winner: CandidateScore?,
    val ranked: List<CandidateScore>,
    val ambiguous: Boolean,
)

object MatchEngine {
    const val RELAXED_TITLE = 0.78
    const val MIN_TITLE = 0.84
    const val STRONG_TITLE = 0.90
    const val MIN_ARTIST = 0.72
    const val STRONG_ARTIST = 0.88
    const val MIN_ALBUM = 0.78
    const val STRONG_ALBUM = 0.82
    const val MIN_TOTAL = 0.80
    const val MIN_TITLE_ALBUM_TOTAL = 0.82
    const val MIN_DURATION = 0.60
    const val MIN_GAP = 0.04

    private val ISRC_REGEX = Regex("^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$")

    fun score(query: TrackQuery, candidate: LyricsCandidate): CandidateScore {
        val title = TextNormalizer.similarity(query.title, candidate.title)
        val artist = artistSimilarity(query, candidate)
        val album = if (query.album.isBlank() || candidate.album.isBlank()) {
            null
        } else {
            TextNormalizer.similarity(query.album, candidate.album)
        }
        val duration = durationSimilarity(query.durationMs, candidate.durationMs)

        val components = buildList {
            add(title to 0.55)
            artist?.let { add(it to 0.30) }
            album?.let { add(it to 0.10) }
            duration?.let { add(it to 0.20) }
        }
        val totalWeight = components.sumOf { it.second }
        val raw = components.sumOf { (value, weight) -> value * weight } / totalWeight

        val localVersions = TextNormalizer.versionTokens(query.title) + TextNormalizer.versionTokens(query.album)
        val remoteVersions = TextNormalizer.versionTokens(candidate.title) + TextNormalizer.versionTokens(candidate.album)
        val conflict = localVersions != remoteVersions && (localVersions.isNotEmpty() || remoteVersions.isNotEmpty())

        val artistConflict = query.artists.size >= 2 && candidate.artists.size >= 2 && query.artists.any { local ->
            candidate.artists.none { remote -> TextNormalizer.similarity(local, remote) >= MIN_ARTIST }
        }

        val localIsrc = normalizeIsrc(query.externalIds)
        val remoteIsrc = normalizeIsrc(candidate.externalIds)
        val isrcMatch = localIsrc != null && remoteIsrc != null && localIsrc == remoteIsrc
        val isrcConflict = localIsrc != null && remoteIsrc != null && localIsrc != remoteIsrc

        val platformIdMatch = hasPlatformIdMatch(query.externalIds, candidate.externalIds)
        val platformIdConflict = hasPlatformIdConflict(candidate.source, query.externalIds, candidate.externalIds)
        val sameRecording = !isrcConflict && !platformIdConflict && (platformIdMatch || isrcMatch)
        val penalized = conflict || artistConflict || isrcConflict || platformIdConflict

        return CandidateScore(
            candidate = candidate,
            score = if (penalized) raw - 0.25 else raw,
            titleScore = title,
            artistScore = artist,
            albumScore = album,
            durationScore = duration,
            versionConflict = conflict,
            artistConflict = artistConflict,
            sameRecording = sameRecording,
            isrcMatch = isrcMatch,
            isrcConflict = isrcConflict,
            platformIdMatch = platformIdMatch,
            platformIdConflict = platformIdConflict,
        )
    }

    fun decide(
        query: TrackQuery,
        candidates: List<LyricsCandidate>,
        accepts: (CandidateScore) -> Boolean = CandidateScore::passesAutomaticGate,
    ): MatchDecision {
        if (query.title.isBlank() || (query.artists.isEmpty() && query.album.isBlank())) {
            return MatchDecision(null, emptyList(), false)
        }
        val (eligibleRaw, rejectedRaw) = candidates.map { score(query, it) }.partition(accepts)
        val eligible = eligibleRaw.sortedWith(CANDIDATE_COMPARATOR)
        val ranked = eligible + rejectedRaw.sortedWith(CANDIDATE_COMPARATOR)
        val best = eligible.firstOrNull() ?: return MatchDecision(null, ranked, false)
        val second = eligible.drop(1).firstOrNull { !sameMetadata(best.candidate, it.candidate) }
        val ambiguous = second != null && !best.sameRecording && best.score - second.score < MIN_GAP
        return MatchDecision(if (ambiguous) null else best, ranked, ambiguous)
    }

    private fun normalizeIsrc(ids: Map<String, String>): String? =
        ids.entries.firstOrNull { it.key.equals("isrc", ignoreCase = true) }
            ?.value
            ?.replace(Regex("[\\s-]+"), "")
            ?.uppercase()
            ?.takeIf(ISRC_REGEX::matches)

    private fun hasPlatformIdMatch(local: Map<String, String>, remote: Map<String, String>): Boolean =
        local.any { (platform, id) ->
            !platform.equals("isrc", ignoreCase = true) && id.isNotBlank() &&
                remote.any { (key, remoteId) -> key.equals(platform, ignoreCase = true) && remoteId == id }
        }

    /**
     * Rejects mismatched serviceId globally and mismatched IDs for the candidate's own platform.
     * Cross-platform IDs listed on aggregate records are not treated as hard conflicts because reissues differ.
     */
    private fun hasPlatformIdConflict(
        source: LyricsSource,
        local: Map<String, String>,
        remote: Map<String, String>,
    ): Boolean {
        val strictKeys = ownPlatformKeys(source) + "serviceid"
        return local.any { (platform, id) ->
            val key = platform.lowercase()
            key in strictKeys && id.isNotBlank() &&
                remote.any { (remoteKey, remoteId) ->
                    remoteKey.equals(platform, ignoreCase = true) && remoteId.isNotBlank() && remoteId != id
                }
        }
    }

    private fun ownPlatformKeys(source: LyricsSource): Set<String> = when (source) {
        LyricsSource.NETEASE -> setOf("ncmmusicid", "neteaseid")
        LyricsSource.QQ -> setOf("qqmusicid", "qqmusicmid")
        LyricsSource.KUGOU -> setOf("kugouhash")
        LyricsSource.KUWO -> setOf("kuwoid")
        LyricsSource.APPLE -> setOf("applemusicid")
        else -> emptySet()
    }

    private fun artistSimilarity(query: TrackQuery, candidate: LyricsCandidate): Double? {
        val localArtists = (query.artists + query.albumArtists)
            .distinctBy(TextNormalizer::compact)
        if (localArtists.isEmpty() || candidate.artists.isEmpty()) return null

        val localCoverage = localArtists.map { local ->
            candidate.artists.maxOf { remote -> TextNormalizer.similarity(local, remote) }
        }.average()
        val remoteCoverage = candidate.artists.map { remote ->
            localArtists.maxOf { local -> TextNormalizer.similarity(local, remote) }
        }.average()
        val strongestPair = localArtists.maxOf { local ->
            candidate.artists.maxOf { remote -> TextNormalizer.similarity(local, remote) }
        }
        val balancedCoverage = minOf(localCoverage, remoteCoverage) * 0.35 +
            maxOf(localCoverage, remoteCoverage) * 0.65
        return maxOf(strongestPair * 0.85, balancedCoverage).coerceIn(0.0, 1.0)
    }

    private fun sameMetadata(left: LyricsCandidate, right: LyricsCandidate): Boolean {
        val sameTitleAndArtists = TextNormalizer.compact(left.title) == TextNormalizer.compact(right.title) &&
            left.artists.map(TextNormalizer::compact).toSet() == right.artists.map(TextNormalizer::compact).toSet()
        val sameAlbum = TextNormalizer.compact(left.album) == TextNormalizer.compact(right.album)
        val sameDuration = left.durationMs != null && right.durationMs != null &&
            abs(left.durationMs - right.durationMs) <= SAME_RECORDING_DURATION_TOLERANCE_MS
        return sameTitleAndArtists && (sameAlbum || sameDuration)
    }

    private fun durationSimilarity(local: Long?, remote: Long?): Double? {
        if (local == null || remote == null || local <= 0 || remote <= 0) return null
        return when (abs(local - remote)) {
            in 0..1_500 -> 1.0
            in 1_501..3_000 -> 0.85
            in 3_001..5_000 -> 0.60
            in 5_001..8_000 -> 0.30
            else -> 0.0
        }
    }

    private const val SAME_RECORDING_DURATION_TOLERANCE_MS = 3_000
    private val CANDIDATE_COMPARATOR = compareByDescending<CandidateScore> { it.sameRecording }
        .thenByDescending { it.score }
        .thenBy { it.candidate.remoteId }
}

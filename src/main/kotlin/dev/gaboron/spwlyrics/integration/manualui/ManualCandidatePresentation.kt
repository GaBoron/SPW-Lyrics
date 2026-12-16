package dev.gaboron.spwlyrics.integration.manualui

import dev.gaboron.spwlyrics.domain.CandidateScore
import dev.gaboron.spwlyrics.domain.LyricsCandidate
import dev.gaboron.spwlyrics.domain.LyricsQuality
import java.util.Locale

internal fun sameCandidate(left: LyricsCandidate, right: LyricsCandidate): Boolean =
    left.source == right.source && left.remoteId == right.remoteId

internal enum class CandidateType(val title: String) {
    ALL("全部类型"), KARAOKE("逐字"), LINE("逐行"), PLAIN("普通"), UNKNOWN("未知"), METADATA("元数据");

    fun matches(row: CandidateScore): Boolean = this == ALL || this == of(row.candidate)

    companion object {
        fun of(candidate: LyricsCandidate): CandidateType = when (candidate.qualityHint) {
            LyricsQuality.KARAOKE_SYNCED -> KARAOKE
            LyricsQuality.LINE_SYNCED -> LINE
            LyricsQuality.PLAIN -> PLAIN
            null -> if (candidate.source.hasLyrics) UNKNOWN else METADATA
        }
    }
}

/** Candidate labels and sorting stay independent of matching gates and list layout. */
internal enum class CandidateColumn(val title: String) {
    PREFERENCE("设置顺序"), SOURCE("来源"), TITLE("歌曲"), ARTIST("歌手"), ALBUM("专辑"), DURATION("时长"), QUALITY("类型"), SCORE("匹配度");

    fun text(row: CandidateScore): String = when (this) {
        PREFERENCE -> ""
        SOURCE -> row.candidate.source.displayName
        TITLE -> row.candidate.title
        ARTIST -> row.candidate.artists.joinToString(" / ")
        ALBUM -> row.candidate.album
        DURATION -> row.candidate.durationMs?.let { "%d:%02d".format(it / 60_000, it / 1_000 % 60) } ?: "—"
        QUALITY -> CandidateType.of(row.candidate).title
        SCORE -> String.format(Locale.ROOT, "%.3f", row.score)
    }

    fun comparator(): Comparator<CandidateScore> = when (this) {
        SCORE -> compareBy { it.score }
        DURATION -> compareBy { it.candidate.durationMs ?: -1L }
        else -> compareBy { text(it) }
    }

}

internal data class CandidateSort(
    val column: CandidateColumn = CandidateColumn.PREFERENCE,
    val descending: Boolean = column == CandidateColumn.SCORE,
) {
    val arrow get() = if (descending) "↓" else "↑"
    val storedValue get() = column.name + if (descending) ":desc" else ":asc"

    fun select(choice: CandidateColumn): CandidateSort =
        if (choice == column) copy(descending = !descending) else CandidateSort(choice)

    companion object {
        fun restore(value: String): CandidateSort {
            val column = CandidateColumn.entries.firstOrNull { it.name == value.substringBefore(':') }
                ?: return CandidateSort()
            return when (value.substringAfter(':', "")) {
                "desc" -> CandidateSort(column, descending = true)
                "asc" -> CandidateSort(column, descending = false)
                else -> CandidateSort(column)
            }
        }
    }

    /** Applied and automatic results stay pinned in that order across sorting, keywords, and source filtering. */
    fun rows(candidates: List<CandidateScore>, automatic: CandidateScore?, applied: CandidateScore?): List<CandidateScore> {
        val pinned = listOfNotNull(applied, automatic).distinctBy { it.candidate.source to it.candidate.remoteId }
        val manual = candidates.filterNot { row -> pinned.any { sameCandidate(it.candidate, row.candidate) } }
        val sorted = if (column == CandidateColumn.PREFERENCE) {
            if (descending) manual.reversed() else manual
        } else {
            val comparator = column.comparator()
            manual.sortedWith(if (descending) comparator.reversed() else comparator)
        }
        return pinned + sorted
    }
}

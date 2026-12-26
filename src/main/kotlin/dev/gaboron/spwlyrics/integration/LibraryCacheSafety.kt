package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.domain.TrackQuery
import dev.gaboron.spwlyrics.storage.CacheOrigin
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The SDK exposes neither scan status nor configured roots. Require two consistent, unfiltered
 * reads and corroborate every vanished library ID independently before reclaiming its file. */
internal fun stableLibrary(first: List<TrackQuery>, second: List<TrackQuery>): Boolean {
    if (first.size != second.size) return false
    val byId = first.associateByTo(mutableMapOf()) { it.trackId }
    return byId.size == first.size && second.all {
        it.trackId.isNotBlank() && it.title.isNotBlank() && it.path.isNotBlank() &&
            byId.remove(it.trackId) == it
    }
}

internal fun confirmedAbsent(
    origin: CacheOrigin,
    library: Map<String, TrackQuery>,
    lookup: (String) -> TrackQuery?,
): Boolean {
    val path = localMediaPath(origin.path)?.takeIf { it.isAbsolute } ?: return false
    val parent = path.parent ?: return false
    if (!Files.isDirectory(parent) || !Files.isReadable(parent)) return false
    if (!Files.notExists(path, NOFOLLOW_LINKS) && !Files.isReadable(path)) return false
    if (origin.trackId.isBlank()) return !origin.inLibrary
    val current = lookup(origin.trackId)
    return current == library[origin.trackId]
}

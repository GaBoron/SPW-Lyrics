package dev.gaboron.spwlyrics.integration

import dev.gaboron.spwlyrics.codec.LyricsContentFilter
import dev.gaboron.spwlyrics.domain.LyricsDocument
import dev.gaboron.spwlyrics.domain.LyricsFormat
import dev.gaboron.spwlyrics.domain.TrackQuery
import javax.management.MBeanServer
import javax.management.ObjectName

/** Sends the current SPW Lyrics contribution through AMLL's optional footer receiver. */
internal class JmxLyricsFooter(private val server: MBeanServer) {
    fun active(): Boolean =
        server.isRegistered(NAME) && server.getAttribute(NAME, "ProtocolVersion") == 1 &&
            server.getAttribute(NAME, "Active") == true

    fun fields(document: LyricsDocument?): List<Pair<String, String>> =
        if (document == null || document.rawTtml != null || document.format == LyricsFormat.TTML) {
            emptyList()
        } else boundedFields(document)

    fun update(query: TrackQuery, fields: List<Pair<String, String>>): Boolean {
        if (!active()) return false
        val identity: List<Any> = if (query.isExternalPlayback) {
            listOf(query.playbackObjectName, query.playbackProvider, query.playbackSessionId, query.playbackTrackRevision, query.playbackUri)
        } else {
            if (query.trackId.isBlank() && query.path.isBlank()) return true
            listOf(query.trackId, query.path)
        }
        val suffix = if (query.isExternalPlayback) "ExternalFooter" else "Footer"
        return if (fields.isEmpty()) {
            invoke("clear$suffix", listOf(PROVIDER_ID) + identity)
        } else {
            val keys = fields.map { it.first }.toTypedArray()
            val values = fields.map { it.second }.toTypedArray()
            invoke("submit$suffix", listOf(PROVIDER_ID, "SPW Lyrics") + identity + listOf(keys, values))
        }
    }

    private fun boundedFields(document: LyricsDocument): List<Pair<String, String>> = buildList {
        var remaining = 32_768
        for ((role, credit) in LyricsContentFilter.creditFields(document).take(64)) {
            val key = role.replace(Regex("\\s+"), " ").trim().take(128)
            val value = credit.take(minOf(4_096, (remaining - key.length).coerceAtLeast(0))).trimEnd()
            if (key.isBlank() || value.isBlank()) continue
            remaining -= key.length + value.length
            add(key to value)
        }
    }

    private fun invoke(operation: String, arguments: List<Any>): Boolean {
        val signature = arguments.map { if (it is Long) "long" else it.javaClass.name }.toTypedArray()
        // AMLL may unload between the availability check and the call.
        return server.invoke(NAME, operation, arguments.toTypedArray(), signature) == true
    }

    companion object {
        val NAME = ObjectName("io.github.gaboron.amllspw:type=FooterReceiver,version=1")
        private const val PROVIDER_ID = "spw-lyrics"
    }
}

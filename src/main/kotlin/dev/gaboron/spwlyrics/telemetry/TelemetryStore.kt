package dev.gaboron.spwlyrics.telemetry

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.time.LocalDate
import java.util.UUID

private val telemetryJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

@Serializable
internal data class PendingReport(
    val day: String,
    val payload: JsonObject,
    var attempts: Int = 0,
    var retry: Long = 0L,
)

@Serializable
internal class TelemetryState(
    val created: String,
    val id: String = UUID.randomUUID().toString(),
    var current: DailyMetrics = DailyMetrics(created),
    val queue: MutableList<PendingReport> = mutableListOf(),
    var faultDay: String = "",
    var backoff: Long = 0L,
) {
    fun trim(today: LocalDate) {
        queue.removeIf { LocalDate.parse(it.day) < today.minusDays(13) || it.attempts >= 5 }
        while (queue.size > 14 || queue.sumOf { telemetryJson.encodeToString(PendingReport.serializer(), it).toByteArray().size + 1 } >= 65536) {
            queue.removeAt(0)
        }
    }
}

/** Only the telemetry background worker touches these files. A declined decision is a durable purge marker. */
internal interface TelemetryStorage {
    fun decision(): Boolean?
    fun load(today: String): TelemetryState
    fun save(value: TelemetryState)
    fun decide(enabled: Boolean)
    fun revoke(): Boolean
    fun purge()
}

internal class TelemetryStore(private val root: Path) : TelemetryStorage {
    private val consent = root.resolve("consent")
    private val state = root.resolve("state.json")
    private val pending = root.resolve("state.tmp")

    private fun checkRoot() {
        check(!Files.isSymbolicLink(root.parent) && !Files.isSymbolicLink(root))
    }

    override fun decision(): Boolean? {
        checkRoot()
        return when {
            Files.notExists(consent, NOFOLLOW_LINKS) -> null
            !Files.isRegularFile(consent, NOFOLLOW_LINKS) -> false
            else -> Files.readString(consent) == "enabled"
        }
    }

    override fun load(today: String): TelemetryState {
        checkRoot()
        if (Files.notExists(state, NOFOLLOW_LINKS)) return TelemetryState(today)
        check(Files.isRegularFile(state, NOFOLLOW_LINKS) && Files.size(state) <= 131072)
        return telemetryJson.decodeFromString(TelemetryState.serializer(), Files.readString(state)).also {
            check(UUID.fromString(it.id).version() == 4)
            LocalDate.parse(it.current.day)
        }
    }

    override fun save(value: TelemetryState) =
        write(state, pending, telemetryJson.encodeToString(TelemetryState.serializer(), value))

    override fun decide(enabled: Boolean) =
        write(consent, root.resolve("consent.tmp"), if (enabled) "enabled" else "declined")

    /**
     * Fail-closed revocation: if writing "declined" fails (e.g. disk full or transient lock),
     * remove or truncate the consent file so restart can NEVER resurrect an old "enabled" state.
     */
    override fun revoke(): Boolean {
        checkRoot()
        val consentTmp = root.resolve("consent.tmp")
        val wroteDeclined = runCatching { decide(false) }.isSuccess
        if (!wroteDeclined) {
            runCatching { Files.deleteIfExists(consentTmp) }
            val deleted = runCatching { Files.deleteIfExists(consent) }.isSuccess
            if (!deleted) {
                runCatching {
                    if (Files.isRegularFile(consent, NOFOLLOW_LINKS)) {
                        Files.write(consent, ByteArray(0), WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)
                    }
                }
            }
        }
        runCatching { Files.deleteIfExists(pending) }
        runCatching { Files.deleteIfExists(state) }
        val consentCleared = runCatching { decision() != true }.getOrDefault(false)
        val stateCleared = runCatching { Files.notExists(state, NOFOLLOW_LINKS) }.getOrDefault(false)
        return consentCleared && stateCleared
    }

    private fun write(path: Path, tmp: Path, value: String) {
        checkRoot()
        Files.createDirectories(root)
        Files.writeString(tmp, value, CREATE, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)
        try {
            Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: UnsupportedOperationException) {
            Files.move(tmp, path, REPLACE_EXISTING)
        }
    }

    override fun purge() {
        checkRoot()
        Files.deleteIfExists(pending)
        Files.deleteIfExists(state)
    }

    companion object {
        fun defaultRoot(): Path = (System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
            ?.let(Path::of) ?: Path.of(System.getProperty("user.home"))).resolve("SPW Lyrics").resolve("telemetry")
    }
}

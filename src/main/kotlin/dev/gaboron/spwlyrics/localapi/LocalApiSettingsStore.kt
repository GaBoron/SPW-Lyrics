package dev.gaboron.spwlyrics.localapi

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import java.util.Properties
import kotlin.io.path.Path

internal data class LocalApiConfig(val port: Int, val token: String)

/**
 * Persists Local Lyrics API port and random access token outside spw-lyrics.json so the token is
 * never mixed with general shareable settings or plugin logs.
 */
internal class LocalApiSettingsStore(private val path: Path) {
    private val lock = Any()

    fun loadOrInitialize(): LocalApiConfig = synchronized(lock) {
        val properties = readProperties()
        val parsedPort = properties.getProperty(KEY_PORT)?.trim()?.toIntOrNull()
        val port = if (parsedPort != null && LocalApiAuth.isValidPort(parsedPort)) parsedPort else LOCAL_API_DEFAULT_PORT
        val existingToken = properties.getProperty(KEY_TOKEN)?.trim()
        val validToken = existingToken?.takeIf(::isValidToken)
        if (validToken != null && parsedPort == port) {
            return LocalApiConfig(port, validToken)
        }
        val config = LocalApiConfig(port, validToken ?: generateToken())
        saveLocked(config)
        config
    }

    fun savePort(port: Int): LocalApiConfig = synchronized(lock) {
        require(LocalApiAuth.isValidPort(port)) { "端口必须是 $LOCAL_API_MIN_PORT 到 $LOCAL_API_MAX_PORT 之间的整数。" }
        val current = loadOrInitialize()
        val updated = current.copy(port = port)
        saveLocked(updated)
        updated
    }

    fun regenerateToken(): LocalApiConfig = synchronized(lock) {
        val current = loadOrInitialize()
        val updated = current.copy(token = generateToken())
        saveLocked(updated)
        updated
    }

    private fun readProperties(): Properties {
        val properties = Properties()
        if (Files.isRegularFile(path)) {
            runCatching {
                Files.newBufferedReader(path, Charsets.UTF_8).use(properties::load)
            }
        }
        return properties
    }

    private fun saveLocked(config: LocalApiConfig) {
        val parent = path.parent
        if (parent != null) Files.createDirectories(parent)
        val temp = Files.createTempFile(parent, "localapi-", ".tmp")
        try {
            restrictPermissions(temp)
            val properties = Properties().apply {
                setProperty(KEY_PORT, config.port.toString())
                setProperty(KEY_TOKEN, config.token)
            }
            Files.newBufferedWriter(temp, Charsets.UTF_8).use { writer ->
                properties.store(writer, "SPW Lyrics Local API settings (keep token private)")
            }
            restrictPermissions(temp)
            try {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
            }
            restrictPermissions(path)
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun restrictPermissions(target: Path) {
        runCatching {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"))
        }
    }

    companion object {
        private const val KEY_PORT = "port"
        private const val KEY_TOKEN = "token"
        private val TOKEN_PATTERN = Regex("^[A-Za-z0-9_-]{32,256}$")
        private val RANDOM = SecureRandom()

        fun defaultPath(root: Path = defaultRoot()): Path = root.resolve("本地歌词API.properties")

        fun defaultRoot(): Path = (System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)
            ?.let(::Path) ?: Path(System.getProperty("user.home"))).resolve("SPW Lyrics")

        fun generateToken(): String {
            val bytes = ByteArray(32)
            RANDOM.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun isValidToken(value: String): Boolean = TOKEN_PATTERN.matches(value)
    }
}

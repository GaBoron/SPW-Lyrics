package dev.gaboron.spwlyrics.diagnostics

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Only the log worker accesses these files. User-requested archives live outside the rotation set. */
internal class LogFiles(
    private val root: Path,
    private val maxBytes: Long = 2L * 1024 * 1024,
    private val maxFiles: Int = 8,
) {
    private val directory = root.resolve("logs")
    private var current: Path? = null

    fun append(bytes: ByteArray) {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            Files.createDirectories(directory)
            check(Files.isDirectory(directory, NOFOLLOW_LINKS))
        }
        val file = current?.takeIf {
            Files.isRegularFile(it, NOFOLLOW_LINKS) && Files.size(it) + bytes.size <= maxBytes
        } ?: run {
            val next = Files.createFile(directory.resolve("spw-lyrics-${UUID.randomUUID()}.log"))
            current = next
            prune()
            next
        }
        Files.write(file, bytes, APPEND, NOFOLLOW_LINKS)
    }

    /** Accept only our exact filenames and regular files, never traverse a link or a subdirectory. */
    fun prune(): List<Path> {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return emptyList()
        val cutoff = Instant.now().minus(Duration.ofDays(7))
        val logs = Files.newDirectoryStream(directory).use { entries ->
            entries.mapNotNull { path ->
                if (!name.matches(path.fileName.toString())) return@mapNotNull null
                val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (attributes.isRegularFile) path to attributes.lastModifiedTime().toInstant() else null
            }.sortedWith(compareByDescending<Pair<Path, Instant>> { it.first == current }.thenByDescending { it.second })
        }
        val retained = mutableListOf<Path>()
        for ((path, modified) in logs) {
            if (modified < cutoff || retained.size >= maxFiles) {
                Files.deleteIfExists(path)
                if (current == path) current = null
            } else retained.add(path)
        }
        return retained
    }

    fun export(): Path {
        val logs = prune()
        check(logs.isNotEmpty()) { "No logs available" }
        val exports = Files.createDirectories(root.resolve("exports"))
        check(Files.isDirectory(exports, NOFOLLOW_LINKS))
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
        val partial = Files.createTempFile(exports, "SPW-Lyrics-$timestamp-", ".tmp")
        try {
            ZipOutputStream(Files.newOutputStream(partial).buffered()).use { zip ->
                for (file in logs.asReversed()) {
                    zip.putNextEntry(ZipEntry(file.fileName.toString()))
                    Files.newInputStream(file, NOFOLLOW_LINKS).use { it.transferTo(zip) }
                    zip.closeEntry()
                }
            }
            return Files.move(partial, exports.resolve("SPW-Lyrics-$timestamp.zip"))
        } finally {
            Files.deleteIfExists(partial)
        }
    }

    private companion object {
        val name = Regex("""spw-lyrics-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\.log""")
    }
}

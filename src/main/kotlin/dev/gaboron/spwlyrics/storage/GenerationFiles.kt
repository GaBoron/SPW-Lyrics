package dev.gaboron.spwlyrics.storage

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A generated draft belongs to these files, not just to a song with the same name. */
@Serializable
internal data class GenerationRevision(
    val audio: String,
    val length: Long,
    val modified: String,
    val identity: String?,
    val sidecars: Map<String, String?>,
)

@Serializable
private data class GenerationBackup(
    val original: String?,
    val latest: String,
    val previous: String?,
)

internal fun replaceGenerationFile(path: Path, bytes: ByteArray) {
    Files.createDirectories(path.parent)
    val temporary = Files.createTempFile(path.parent, ".lyrics-", ".tmp")
    try {
        Files.write(temporary, bytes)
        try {
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, path, REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temporary)
    }
}

/** Never persist paths to restore. Compute each destination from the selected local track. */
internal class GenerationFiles(
    private val root: Path,
    private val tags: AudioMetadataStore = FileAudioMetadataStore(),
) {
    fun sidecar(audio: Path, extension: String): Path {
        require(extension in extensions)
        val path = audio.resolveSibling(audio.fileName.toString().substringBeforeLast('.') + "." + extension)
        require(!Files.isSymbolicLink(path) && !(Files.exists(path) && Files.isSameFile(audio, path))) {
            "歌词路径指向链接或歌曲本身。"
        }
        return path
    }

    fun revision(audio: Path): GenerationRevision {
        val info = Files.readAttributes(audio, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(info.isRegularFile) { "请选择本地歌曲文件。" }
        val hashes = extensions.associateWith { readSidecar(sidecar(audio, it))?.digest() }
        return GenerationRevision(audio.toString(), info.size(), info.lastModifiedTime().toString(), info.fileKey()?.toString(), hashes)
    }

    fun embedded(audio: Path) = tags.read(audio).metadata.lyrics

    fun canRestore(audio: Path) = destinations.any { Files.isRegularFile(backupPath(audio, it)) }

    /** Back up only lyrics, never entire audio files. Record the earliest version before the first write. */
    fun save(audio: Path, expected: GenerationRevision, target: String, text: String): GenerationRevision {
        require(target in destinations)
        val bytes = text.toByteArray()
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES) { "生成的歌词为空或超过 4 MB。" }
        val snapshot = if (target == EMBEDDED) tags.read(audio) else null
        val original = snapshot?.metadata?.lyrics?.toByteArray() ?: readSidecar(sidecar(audio, target))
        val history = backupPath(audio, target)
        val existing = readBackup(history)
        val before = original?.digest()
        existing?.checkCurrent(before)
        check(revision(audio) == expected) { "歌曲或歌词在生成后发生变化，请重新生成。" }
        if (before == bytes.digest()) return expected

        val first = if (existing != null) existing.original else original?.let { Base64.getEncoder().encodeToString(it) }
        // If a process is interrupted before committing, either side of this transition can be recovered.
        val backup = GenerationBackup(first, bytes.digest(), before)
        replaceGenerationFile(history, Json.encodeToString(backup).toByteArray())
        if (snapshot != null) {
            tags.save(snapshot, snapshot.metadata.copy(lyrics = text))
        } else {
            val path = sidecar(audio, target)
            check(readSidecar(path)?.digest() == before) { "目标歌词已被修改，请重新生成。" }
            replaceGenerationFile(path, bytes)
        }
        // Once committed, a manual edit back to an intermediate version is an external change too.
        replaceGenerationFile(history, Json.encodeToString(backup.copy(previous = backup.latest)).toByteArray())
        return revision(audio)
    }

    fun restore(audio: Path) {
        val backups = destinations.mapNotNull { target ->
            readBackup(backupPath(audio, target))?.let { target to it }
        }
        require(backups.isNotEmpty()) { "没有可恢复的歌词。" }
        // Check every destination before changing any. A second attempt can finish a partial restore.
        backups.forEach { (target, backup) ->
            val current = if (target == EMBEDDED) embedded(audio).toByteArray() else readSidecar(sidecar(audio, target))
            backup.checkCurrent(current?.digest())
        }
        backups.forEach { (target, backup) ->
            val original = backup.original?.let { Base64.getDecoder().decode(it) }
            if (target == EMBEDDED) {
                val snapshot = tags.read(audio)
                val current = snapshot.metadata.lyrics.toByteArray()
                backup.checkCurrent(current.digest())
                val lyrics = checkNotNull(original).decodeToString(throwOnInvalidSequence = true)
                if (lyrics != snapshot.metadata.lyrics) tags.save(snapshot, snapshot.metadata.copy(lyrics = lyrics))
            } else {
                val path = sidecar(audio, target)
                val current = readSidecar(path)
                backup.checkCurrent(current?.digest())
                if (original != null) {
                    if (!original.contentEquals(current)) replaceGenerationFile(path, original)
                } else if (current != null) {
                    // A newly-created sidecar had no predecessor. Keep it recoverable outside the music folder.
                    val recovered = Files.createDirectories(root.resolve("已撤回"))
                    val copy = Files.createTempFile(recovered, "lyrics-", ".$target")
                    Files.write(copy, current)
                    check(Files.mismatch(copy, path) == -1L) { "歌词已变化，未撤回。" }
                    Files.delete(path)
                }
            }
        }
        backups.forEach { (target, _) -> Files.deleteIfExists(backupPath(audio, target)) }
    }

    private fun GenerationBackup.checkCurrent(value: String?) {
        check(value == latest || value == previous || value == original?.let { Base64.getDecoder().decode(it).digest() }) {
            "检测到其他程序修改了歌词，已保留文件和备份。"
        }
    }

    private fun backupPath(audio: Path, target: String): Path =
        root.resolve("备份").resolve(audio.toString().toByteArray().digest()).resolve("$target.json")

    private fun readBackup(path: Path): GenerationBackup? =
        if (Files.notExists(path)) null else Json.decodeFromString<GenerationBackup>(Files.readString(path))

    private fun readSidecar(path: Path): ByteArray? {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "歌词路径不是普通文件。" }
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
            .also { require(it.size <= MAX_BYTES) { "歌词文件超过 4 MB。" } }
    }

    private fun ByteArray.digest() = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(this))

    companion object {
        const val EMBEDDED = "embedded"
        val extensions = listOf("ttml", "spl", "lrc")
        private val destinations = extensions + EMBEDDED
        private const val MAX_BYTES = 4_000_000
    }
}

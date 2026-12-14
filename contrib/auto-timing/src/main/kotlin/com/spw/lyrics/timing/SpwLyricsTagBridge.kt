package com.spw.lyrics.timing

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

/** 复用 SPW 宿主检索顺序配置与 JAudioTagger，实现安全的歌词读取与双校验落盘。 */
internal object SpwLyricsTagBridge {
    private val audioIoClass by lazy { Class.forName(SpwHostSymbols.TAG_AUDIO_IO_CLASS) }
    private val audioFileClass by lazy { Class.forName(SpwHostSymbols.TAG_AUDIO_FILE_CLASS) }
    private val tagClass by lazy { Class.forName(SpwHostSymbols.TAG_CLASS) }
    private val keyClass by lazy { Class.forName(SpwHostSymbols.TAG_FIELD_KEY_CLASS) }
    private val tagFieldClass by lazy { Class.forName(SpwHostSymbols.TAG_FIELD_CLASS) }
    private val tagTextFieldClass by lazy { Class.forName(SpwHostSymbols.TAG_TEXT_FIELD_CLASS) }
    private val artworkClass by lazy { Class.forName(SpwHostSymbols.TAG_ARTWORK_CLASS) }

    private val defaultOrder = listOf(LyricsOrigin.SPL, LyricsOrigin.LRC, LyricsOrigin.EMBEDDED)

    fun readLyricsRetrievalOrder(): List<LyricsOrigin> = runCatching {
        val appConfigCls = Class.forName(SpwHostSymbols.APP_CONFIG_CLASS)
        val instance = appConfigCls.getField("INSTANCE").get(null)
        val rawList = appConfigCls.getMethod(SpwHostSymbols.APP_CONFIG_LYRICS_ORDER_METHOD).invoke(instance) as? List<*>
            ?: return defaultOrder
        val mapped = rawList.mapNotNull { entry ->
            when ((entry as? Enum<*>)?.name) {
                "Spl" -> LyricsOrigin.SPL
                "Lrc" -> LyricsOrigin.LRC
                "Embedded" -> LyricsOrigin.EMBEDDED
                else -> null
            }
        }.distinct()
        if (mapped.isEmpty()) defaultOrder else mapped
    }.getOrElse { error ->
        TimingLog.warnOnce("retrieval-order", "读取宿主歌词检索顺序失败，使用默认顺序 SPL>LRC>Embedded", error)
        defaultOrder
    }

    fun readEmbeddedLyrics(audioPath: Path): String? {
        val ext = PathRules.extensionOf(audioPath.toString())
        if (ext == "flac") {
            return FlacFastLyricsReader.readLyrics(audioPath)
        }
        return runCatching {
            val audio = openAudioFile(audioPath)
            val tag = audioFileClass.getMethod(SpwHostSymbols.TAG_GET_METHOD).invoke(audio) ?: return null
            extractLyricsFromTag(tag)
        }.onFailure { err ->
            TimingLog.warnOnce("read-embedded:$ext", "读取内嵌歌词失败（.$ext）", err)
        }.getOrNull()
    }

    fun writeSidecarFileAtomic(targetPath: Path, content: String): Result<Path> = runCatching {
        targetPath.parent?.let(Files::createDirectories)
        val temp = targetPath.resolveSibling("${targetPath.fileName}.${UUID.randomUUID()}.tmp")
        Files.writeString(temp, content, StandardCharsets.UTF_8)
        try {
            Files.move(temp, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, targetPath, StandardCopyOption.REPLACE_EXISTING)
        }
        targetPath
    }

    /** 双校验安全写入内嵌歌词（写前占用探测 + 文件快照 + 写后核验歌词/封面/基础标签零变动）。 */
    fun writeEmbeddedLyricsSafe(audioPath: Path, lyricsText: String): Result<String> = runCatching {
        val ext = PathRules.extensionOf(audioPath.toString())
        require(PathRules.isSupportedEmbeddedWriteAudio(ext)) { "暂不支持写入 .$ext 格式的内嵌歌词" }
        require(PathRules.isOrdinaryExistingFile(audioPath)) { "目标音频文件不存在或为符号链接" }
        require(Files.isWritable(audioPath)) { "音频文件不可写，请检查权限或只读属性" }
        if (!isWriteAccessAvailable(audioPath)) {
            error("文件正被占用（例如正在播放中），已跳过写入以避免损坏")
        }

        val beforeStamp = fileStamp(audioPath)
        val beforeSnapshot = captureGuardSnapshot(audioPath)

        val audio = openAudioFile(audioPath)
        val tag = audioFileClass.getMethod(SpwHostSymbols.TAG_CREATE_METHOD).invoke(audio)
        val lyricsKey = fieldKey(SpwHostSymbols.TAG_FIELD_LYRICS)
        if (lyricsText.isEmpty()) {
            tagClass.getMethod(SpwHostSymbols.TAG_DELETE_METHOD, keyClass).invoke(tag, lyricsKey)
        } else {
            tagClass.getMethod(SpwHostSymbols.TAG_SET_METHOD, keyClass, Array<String>::class.java)
                .invoke(tag, lyricsKey, arrayOf(lyricsText))
        }

        check(beforeStamp == fileStamp(audioPath)) { "提交前文件已被外部修改，已中止写入" }
        check(isWriteAccessAvailable(audioPath)) { "提交前文件被占用，已中止写入" }

        audioFileClass.getMethod(SpwHostSymbols.TAG_COMMIT_METHOD).invoke(audio)

        val afterAudio = openAudioFile(audioPath)
        val afterTag = audioFileClass.getMethod(SpwHostSymbols.TAG_GET_METHOD).invoke(afterAudio)
            ?: error("写后重读标签为空")
        val afterLyrics = extractLyricsFromTag(afterTag).orEmpty()
        check(afterLyrics == lyricsText) { "写后重读歌词内容与目标不一致" }

        val afterSnapshot = captureGuardSnapshot(audioPath)
        check(afterSnapshot.artworkHashes == beforeSnapshot.artworkHashes) {
            "写后封面哈希发生变动，请核实音频文件"
        }
        check(afterSnapshot.basicTags == beforeSnapshot.basicTags) {
            "写后标题/歌手/专辑标签发生变动，请核实音频文件"
        }
        "内嵌歌词已写入并完成双校验（封面与其他标签零变动）"
    }

    private fun extractLyricsFromTag(tag: Any): String? {
        val lyricsKey = fieldKey(SpwHostSymbols.TAG_FIELD_LYRICS)
        val values = (tagClass.getMethod(SpwHostSymbols.TAG_ALL_METHOD, keyClass).invoke(tag, lyricsKey) as? List<*>)
            ?.mapNotNull { it as? String }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (values.isNotEmpty()) return values.joinToString("\n")

        // 兼容 ID3v2 TXXX 描述为 LYRICS / UNSYNCEDLYRICS 的自定义帧
        val fields = (tagClass.getMethod(SpwHostSymbols.TAG_GET_FIELDS_METHOD, String::class.java)
            .invoke(tag, "TXXX") as? List<*>)
            .orEmpty()
        for (field in fields) {
            if (field == null || !tagFieldClass.isInstance(field)) continue
            val rawStr = field.toString()
            if (rawStr.contains("LYRICS", ignoreCase = true) && tagTextFieldClass.isInstance(field)) {
                val content = tagTextFieldClass.getMethod(SpwHostSymbols.TAG_TEXT_FIELD_CONTENT_METHOD)
                    .invoke(field) as? String
                if (!content.isNullOrBlank()) return content
            }
        }
        return null
    }

    private data class TagGuardSnapshot(
        val basicTags: Map<String, List<String>>,
        val artworkHashes: List<String>
    )

    private fun captureGuardSnapshot(audioPath: Path): TagGuardSnapshot {
        val audio = openAudioFile(audioPath)
        val tag = audioFileClass.getMethod(SpwHostSymbols.TAG_GET_METHOD).invoke(audio)
        if (tag == null) return TagGuardSnapshot(emptyMap(), emptyList())

        val guardKeys = listOf(
            SpwHostSymbols.TAG_FIELD_TITLE,
            SpwHostSymbols.TAG_FIELD_ARTIST,
            SpwHostSymbols.TAG_FIELD_ALBUM
        )
        val tagsMap = guardKeys.associateWith { keyName ->
            val keyObj = fieldKey(keyName)
            (tagClass.getMethod(SpwHostSymbols.TAG_ALL_METHOD, keyClass).invoke(tag, keyObj) as? List<*>)
                ?.mapNotNull { it as? String }
                .orEmpty()
        }
        val artworkHashes = (tagClass.getMethod(SpwHostSymbols.TAG_ARTWORK_LIST_METHOD).invoke(tag) as? List<*>)
            .orEmpty()
            .mapNotNull { art ->
                art?.let { artworkClass.getMethod(SpwHostSymbols.TAG_ARTWORK_DATA_METHOD).invoke(it) as? ByteArray }
            }
            .map(::sha256Hex)
        return TagGuardSnapshot(tagsMap, artworkHashes)
    }

    private fun openAudioFile(path: Path): Any =
        audioIoClass.getMethod(SpwHostSymbols.TAG_READ_METHOD, java.io.File::class.java)
            .invoke(null, path.toFile()) ?: error("宿主 JAudioTagger 返回空音频对象")

    private fun fieldKey(name: String): Any =
        keyClass.getField(name).get(null)

    private fun fileStamp(path: Path): Triple<Long, String, String> {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        return Triple(attrs.size(), attrs.lastModifiedTime().toString(), attrs.fileKey()?.toString().orEmpty())
    }

    internal fun isWriteAccessAvailable(path: Path): Boolean = try {
        FileChannel.open(path, StandardOpenOption.WRITE).use { }
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

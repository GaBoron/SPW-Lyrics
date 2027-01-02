package dev.gaboron.spwlyrics.storage

import dev.gaboron.spwlyrics.domain.LyricsSource
import dev.gaboron.spwlyrics.domain.TrackChorus
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.aiff.AiffTag
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.id3.AbstractID3v2Frame
import org.jaudiotagger.tag.id3.AbstractID3v2Tag
import org.jaudiotagger.tag.id3.ID3v1Tag
import org.jaudiotagger.tag.id3.ID3v24Tag
import org.jaudiotagger.tag.id3.framebody.FrameBodyTXXX
import org.jaudiotagger.tag.mp4.Mp4Tag
import org.jaudiotagger.tag.mp4.field.Mp4TagReverseDnsField
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import org.jaudiotagger.tag.wav.WavTag
import java.nio.file.Files
import java.nio.file.Path

/** Reads and writes the custom `CHORUS` tag across MP3, FLAC, OGG, M4A/MP4, WAV, and AIFF. */
internal object EmbeddedChorusTags {
    private const val TAG_KEY = "CHORUS"
    private const val MP4_ISSUER = "com.apple.iTunes"

    fun read(tag: Tag): String {
        if (tag is ID3v1Tag) return ""
        return when (tag) {
            is FlacTag -> tag.vorbisCommentTag?.getFirst(TAG_KEY).orEmpty().trim()
            is VorbisCommentTag -> tag.getFirst(TAG_KEY).orEmpty().trim()
            is AbstractID3v2Tag -> readId3v2(tag)
            is WavTag -> tag.iD3Tag?.let(::readId3v2).orEmpty()
            is AiffTag -> tag.iD3Tag?.let(::readId3v2).orEmpty()
            is Mp4Tag -> readMp4(tag)
            else -> ""
        }
    }

    fun write(tag: Tag, value: String) {
        val trimmed = value.trim()
        when (tag) {
            is FlacTag -> writeVorbis(tag.vorbisCommentTag, trimmed)
            is VorbisCommentTag -> writeVorbis(tag, trimmed)
            is AbstractID3v2Tag -> writeId3v2(tag, trimmed)
            is WavTag -> {
                val id3 = tag.iD3Tag ?: ID3v24Tag().also { tag.iD3Tag = it }
                writeId3v2(id3, trimmed)
            }
            is AiffTag -> {
                val id3 = tag.iD3Tag ?: ID3v24Tag().also { tag.iD3Tag = it }
                writeId3v2(id3, trimmed)
            }
            is Mp4Tag -> writeMp4(tag, trimmed)
            else -> error("当前音频格式暂不支持写入副歌点标签。")
        }
    }

    fun readFromFile(path: Path): TrackChorus? = runCatching {
        if (!Files.isRegularFile(path)) return null
        val tag = AudioFileIO.read(path.toFile()).tag ?: return null
        val raw = read(tag).takeIf(String::isNotBlank) ?: return null
        TrackChorus.parseRange(raw, source = LyricsSource.LOCAL)
    }.getOrNull()

    private fun readId3v2(tag: AbstractID3v2Tag): String {
        val frames = tag.getFields("TXXX")
        for (field in frames) {
            val body = (field as? AbstractID3v2Frame)?.body as? FrameBodyTXXX ?: continue
            if (body.description.equals(TAG_KEY, ignoreCase = true)) {
                return body.textWithoutTrailingNulls.trim()
            }
        }
        return ""
    }

    private fun writeId3v2(tag: AbstractID3v2Tag, value: String) {
        val preserved = tag.getFields("TXXX").filter { field ->
            val body = (field as? AbstractID3v2Frame)?.body as? FrameBodyTXXX
            body == null || !body.description.equals(TAG_KEY, ignoreCase = true)
        }
        tag.removeFrame("TXXX")
        preserved.forEach { tag.addField(it) }
        if (value.isNotEmpty()) {
            val frame = tag.createFrame("TXXX")
            val encoding: Byte = if (tag is ID3v24Tag) 3 else 1
            frame.body = FrameBodyTXXX(encoding, TAG_KEY, value)
            tag.addField(frame)
        }
    }

    private fun writeVorbis(tag: VorbisCommentTag?, value: String) {
        requireNotNull(tag) { "当前文件缺少 Vorbis 标签块。" }
        tag.deleteField(TAG_KEY)
        if (value.isNotEmpty()) {
            tag.addField(TAG_KEY, value)
        }
    }

    private fun readMp4(tag: Mp4Tag): String {
        val fields = tag.getFields(Mp4TagReverseDnsField.IDENTIFIER)
        for (field in fields) {
            val rdns = field as? Mp4TagReverseDnsField ?: continue
            if (rdns.descriptor.equals(TAG_KEY, ignoreCase = true)) {
                return rdns.content.orEmpty().trim()
            }
        }
        return ""
    }

    private fun writeMp4(tag: Mp4Tag, value: String) {
        val preserved = tag.getFields(Mp4TagReverseDnsField.IDENTIFIER).filter { field ->
            val rdns = field as? Mp4TagReverseDnsField
            rdns == null || !rdns.descriptor.equals(TAG_KEY, ignoreCase = true)
        }
        tag.deleteField(Mp4TagReverseDnsField.IDENTIFIER)
        preserved.forEach { tag.addField(it) }
        if (value.isNotEmpty()) {
            tag.addField(Mp4TagReverseDnsField(Mp4TagReverseDnsField.IDENTIFIER, MP4_ISSUER, TAG_KEY, value))
        }
    }
}

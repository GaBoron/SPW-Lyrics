package dev.gaboron.spwlyrics.integration.generationui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.gaboron.spwlyrics.domain.EditableLyrics
import dev.gaboron.spwlyrics.integration.metadataui.MetadataEditorState
import dev.gaboron.spwlyrics.storage.AudioFileRevision
import java.nio.file.Path

/** Immutable document identity survives reparsing and a workspace round trip. */
internal data class DraftSource(val path: Path, val revision: AudioFileRevision, val raw: String) {
    fun matches(current: MetadataEditorState): Boolean =
        current.loaded?.path == path && current.loaded.revision == revision && current.draft.lyrics == raw &&
            !current.validating && current.previewError == null
}

internal class BackgroundDraft(val audio: Path, val lyrics: EditableLyrics, val source: DraftSource?) {
    val ttml get() = lyrics.raw
}
internal data class TimingNotice(val message: String, val failed: Boolean, val batch: Boolean)

/** EDT only. A closed editor must not be retained by downloads, inference or result callbacks. */
internal class BackgroundTiming {
    private var editor: ((EditableLyrics) -> Boolean)? = null
    var drafts by mutableStateOf(emptyList<BackgroundDraft>())
        private set
    var notice by mutableStateOf<TimingNotice?>(null)
        private set

    fun attach(apply: (EditableLyrics) -> Boolean) {
        editor = apply
    }

    fun detach() {
        editor = null
    }

    fun deliver(audio: Path, lyrics: EditableLyrics, source: DraftSource? = null): Boolean {
        val target = editor
        detach()
        if (target?.invoke(lyrics) == true) return true
        drafts = drafts + BackgroundDraft(audio, lyrics, source)
        return false
    }

    fun opened(draft: BackgroundDraft) {
        drafts = drafts - draft
        if (drafts.isEmpty() && notice?.batch == false) dismiss()
    }

    fun dismiss() {
        notice = null
    }

    fun finish(progress: String, error: String?, batch: Boolean) {
        notice = TimingNotice(error ?: progress, error != null, batch)
    }
}

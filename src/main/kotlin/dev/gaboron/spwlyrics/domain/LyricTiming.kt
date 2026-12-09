package dev.gaboron.spwlyrics.domain

internal data class TimingCursor(val lineId: Int, val word: Int)
internal enum class TimingMark { START, CONNECT, END }
internal enum class TimingJudge(val label: String) { DOWN("按下时刻"), UP("松开时刻"), MIDDLE("按下与松开的中点") }
internal enum class TimingSplit(val label: String) {
    WHITESPACE("空格分词"), CJK("CJK字符拆分"), ENGLISH_SYLLABLES("英文音节拆分"), JAPANESE_READING("日语读音分词")
}

internal enum class TimingTextFormat(val label: String) {
    CAPITALIZE_LINE("首字母大写转化"), ENGLISH_PUNCTUATION("英文标点规范化"),
    FULLWIDTH_PUNCTUATION("转为全角标点"), HALFWIDTH_PUNCTUATION("转为半角标点")
}
internal data class TimingOptions(val smartFirst: Boolean = false, val smartLast: Boolean = false, val offsetMs: Int = 0)
internal data class TimingProgress(val cursor: TimingCursor? = null, val firstStarted: TimingCursor? = null, val emptyBeat: Int = 0)
internal data class TimingChange(val lines: Map<Int, EditableLyricLine>, val progress: TimingProgress)

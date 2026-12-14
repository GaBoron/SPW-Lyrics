package dev.gaboron.spwlyrics.domain

internal data class AutoTimingOptions(
    val language: String = "auto",
    val separate: Boolean = false,
    val gpu: Boolean = true,
    val mirrorFirst: Boolean = true,
) {
    companion object {
        val languages = mapOf("auto" to "自动识别", "zh" to "中文", "ja" to "日语", "en" to "英语", "ko" to "韩语")
    }
}

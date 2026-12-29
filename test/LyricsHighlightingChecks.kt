package dev.gaboron.spwlyrics.regression

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import dev.gaboron.spwlyrics.integration.metadataui.LyricsHighlighting

internal fun checkLyricsHighlighting() {
    for (dark in listOf(false, true)) {
        val highlighter = LyricsHighlighting(if (dark) Color.White else Color.Black)
        val backdrop = if (dark) Color.White else Color.Black
        val surface = highlighter.background.compositeOver(backdrop).luminance()
        fun highlight(raw: String): AnnotatedString {
            val result = highlighter.filter(AnnotatedString(raw))
            check(result.text.text == raw && result.offsetMapping === OffsetMapping.Identity)
            for (span in result.text.spanStyles) {
                val ink = span.item.color.luminance()
                val contrast = (maxOf(ink, surface) + 0.05f) / (minOf(ink, surface) + 0.05f)
                check(contrast >= 4.5f) { "Low contrast on acrylic: $contrast" }
            }
            return result.text
        }
        fun AnnotatedString.colorOf(token: String) =
            spanStyles.single { text.substring(it.start, it.end) == token }.item.color

        val timed = highlight("[ar:示例]  \r\n[00:01.00]字<00:01:123456>🎵[00:02]")
        check(timed.colorOf("[ar:") != timed.colorOf("示例"))
        check(timed.colorOf("[00:01.00]") == timed.colorOf("[00:02]"))
        check(timed.colorOf("[00:02]") != timed.colorOf("<00:01:123456>"))
        check(timed.spanStyles.size == 6)

        val xml = highlight("""<tt><!-- <p/> --><p begin='1s' xml:lang="zh">字<![CDATA[<span/>]]></p></tt>""")
        check(setOf(xml.colorOf("<p"), xml.colorOf("begin"), xml.colorOf("'1s'"),
            xml.colorOf("\"zh\""), xml.colorOf("<!-- <p/> -->")).size == 5)
        check(xml.spanStyles.none { "字" in xml.text.substring(it.start, it.end) ||
            "span" in xml.text.substring(it.start, it.end) })
        check(highlight("<tt><p begin='1").spanStyles.isNotEmpty())
        check(highlight("普通文本 [副歌] <3").spanStyles.isEmpty())
    }
}

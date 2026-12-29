package dev.gaboron.spwlyrics.integration.metadataui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

internal class LyricsHighlighting(textColor: Color) : VisualTransformation {
    // Acrylic surfaces can be translucent white even when the host uses light text.
    private val dark = textColor.luminance() > 0.5f
    val background = if (dark) Color(0xB8050911) else Color(0xC4FFFFFF)

    private val tag = SpanStyle(color = if (dark) Color(0xFFACCBEB) else Color(0xFF204D7A))
    private val key = SpanStyle(color = if (dark) Color(0xFFE3BFFF) else Color(0xFF612D80))
    private val value = SpanStyle(color = if (dark) Color(0xFF9CE2C9) else Color(0xFF00543F))
    private val time = SpanStyle(color = if (dark) Color(0xFFFFD095) else Color(0xFF793B06))
    private val comment = SpanStyle(color = if (dark) Color(0xFFBBC4CF) else Color(0xFF454F5B))

    override fun filter(text: AnnotatedString): TransformedText {
        val source = text.text
        val result = AnnotatedString.Builder(text)
        val first = source.indexOfFirst { !it.isWhitespace() && it != '\uFEFF' }
        if (first >= 0 && source[first] == '<' && source.getOrNull(first + 1)?.isDigit() != true) {
            highlightXml(source, result)
        } else {
            for (match in timedToken.findAll(source)) {
                val start = match.range.first
                val end = match.range.last + 1
                val name = match.groups[1]
                if (name != null) {
                    val split = name.range.last + 1
                    result.addStyle(key, name.range.first, split)
                    if (split < end - 1) result.addStyle(value, split, end - 1)
                    result.addStyle(key, end - 1, end)
                } else {
                    result.addStyle(if (source[start] == '[') tag else time, start, end)
                }
            }
        }
        return TransformedText(result.toAnnotatedString(), OffsetMapping.Identity)
    }

    // Scan incomplete drafts without requiring a valid XML tree.
    private fun highlightXml(source: String, result: AnnotatedString.Builder) {
        var cursor = 0
        while (true) {
            val start = source.indexOf('<', cursor)
            if (start < 0) return
            val closing = when {
                source.startsWith("<!--", start) -> "-->"
                source.startsWith("<![CDATA[", start) -> "]]>"
                else -> null
            }
            if (closing != null) {
                val end = source.indexOf(closing, start + 4)
                cursor = if (end < 0) source.length else end + closing.length
                if (closing == "-->") result.addStyle(comment, start, cursor)
                continue
            }
            cursor = start + 1
            var attribute = ""
            for (token in xmlToken.findAll(source, start)) {
                val from = token.range.first
                if (from > start && source[from] == '<') break
                cursor = token.range.last + 1
                val style = when (source[from]) {
                    '<', '>', '/', '?' -> tag
                    '"', '\'' -> if (attribute in timingNames) time else value
                    else -> {
                        attribute = token.value
                        key
                    }
                }
                result.addStyle(style, from, cursor)
                if (source[cursor - 1] == '>') break
            }
        }
    }

    private companion object {
        const val CLOCK = """\d{1,3}:\d{1,2}(?:[.:]\d{1,6})?"""
        val timedToken = Regex("""(?m)^[ \t\uFEFF]*(\[[A-Za-z][\w-]*:).*](?=[ \t]*$)|\[$CLOCK]|<$CLOCK>""")
        val xmlToken = Regex("""<[/?]?[\w:.-]*|[/?]?>|"[^"<]*"|'[^'<]*'|[\w:.-]+""")
        val timingNames = setOf("begin", "end", "dur")
    }
}

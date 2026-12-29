package dev.gaboron.spwlyrics.integration.metadataui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

internal class LyricsHighlighting(dark: Boolean) : VisualTransformation {
    private val tag = SpanStyle(color = if (dark) Color(0xFF8BC7FF) else Color(0xFF1457A6))
    private val key = SpanStyle(color = if (dark) Color(0xFFD4ACFF) else Color(0xFF7839A3))
    private val value = SpanStyle(color = if (dark) Color(0xFF81DBBD) else Color(0xFF006950))
    private val time = SpanStyle(color = if (dark) Color(0xFFFFC078) else Color(0xFF98450B))
    private val comment = SpanStyle(color = if (dark) Color(0xFFA4B0BD) else Color(0xFF586574))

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

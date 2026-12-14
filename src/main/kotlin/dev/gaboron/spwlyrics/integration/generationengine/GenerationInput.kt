package dev.gaboron.spwlyrics.integration.generationengine

import dev.gaboron.spwlyrics.domain.LyricWord
import dev.gaboron.spwlyrics.domain.LyricsDocument
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** Repeated lyrics must map by position, not by text. Never round-trip unrelated TTML fields. */
internal class GenerationInput(private val source: LyricsDocument) {
    private val lines = source.lines.withIndex().filter { (_, line) ->
        !line.sourceCredit && !line.background && line.startMs != null && line.text.isNotBlank()
    }.sortedBy { it.value.startMs }
    private val targets = lines.filter { it.value.words.isEmpty() }

    fun payload(): JsonObject {
        require(targets.isNotEmpty()) { "没有可生成的逐行歌词。" }
        val nextStart = lines.mapNotNull { it.value.startMs }.distinct().zipWithNext().toMap()
        return buildJsonObject {
            put("lines", JsonArray(targets.map { (_, line) ->
                val start = requireNotNull(line.startMs)
                require(start in 0..Int.MAX_VALUE.toLong()) { "歌词时间超出有效范围。" }
                val end = line.endMs?.takeIf { it > start } ?: nextStart[start] ?: (start + 5_000)
                buildJsonObject {
                    put("startMs", start)
                    put("endMs", end)
                    put("text", line.text)
                }
            }))
        }
    }

    /** Anchor each gap to the untouched timed lines on either side, even when two verses repeat. */
    fun constrain(acoustic: JsonObject): JsonObject {
        val rows = acoustic.getValue("lines").jsonArray
        require(rows.size == targets.size) { "生成结果与原歌词行数不一致。" }
        if (targets.size == lines.size) return acoustic
        val timed = lines.filter { it.value.words.isNotEmpty() }
        var cursor = 0
        val bounded = targets.mapIndexed { index, target ->
            while (cursor < timed.size && timed[cursor].value.startMs!! < target.value.startMs!!) cursor++
            val lower = timed.getOrNull(cursor - 1)?.value?.words?.lastOrNull()?.endMs
            val upper = timed.getOrNull(cursor)?.value?.words?.firstOrNull()?.startMs
            buildJsonObject {
                rows[index].jsonObject.forEach { (name, value) -> put(name, value) }
                if (lower != null) put("lowerBoundMs", lower)
                if (upper != null) put("upperBoundMs", upper)
            }
        }
        return JsonObject(acoustic + ("lines" to JsonArray(bounded)))
    }

    fun project(result: JsonObject): LyricsDocument {
        val rows = result.getValue("lines").jsonArray
        require(rows.size == targets.size) { "生成结果与原歌词行数不一致。" }
        val updated = source.lines.toMutableList()
        for ((i, target) in targets.withIndex()) {
            val original = target.value
            val words = rows[i].jsonObject.getValue("cells").jsonArray.map { item ->
                val cell = item.jsonObject
                LyricWord(
                    cell.getValue("startMs").jsonPrimitive.long,
                    cell.getValue("endMs").jsonPrimitive.long,
                    cell.getValue("text").jsonPrimitive.content,
                )
            }.toMutableList()
            require(words.isNotEmpty() && words.joinToString("") { it.text } == original.text.trim()) {
                "第 ${target.index + 1} 行生成结果与原文不一致。"
            }
            // The phonetic tokenizer ignores surrounding whitespace; the source text must still round-trip.
            words[0] = words.first().copy(text = original.text.takeWhile(Char::isWhitespace) + words.first().text)
            words[words.lastIndex] = words.last().copy(text = words.last().text + original.text.takeLastWhile(Char::isWhitespace))
            updated[target.index] = original.copy(
                startMs = words.first().startMs,
                endMs = words.last().endMs,
                words = words,
            )
        }
        return source.copy(lines = updated, rawTtml = null)
    }
}

package dev.gaboron.spwlyrics.application.generation

import dev.gaboron.spwlyrics.domain.LyricWord
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.math.round

/** Convert raw acoustic hits to display timings, retaining source indices and unaligned rows. */
internal fun processAlignment(raw: JsonObject): JsonObject {
    val duration = raw.getValue("audioDurationMs").jsonPrimitive.long
    require(duration in 1..Int.MAX_VALUE.toLong()) { "无法读取音频时长。" }
    val rms = VocalEnvelope(raw.getValue("rms").jsonPrimitive.content, 20)
    val onsets = raw.getValue("onsetRms").jsonPrimitive.content.takeIf { it.isNotEmpty() }?.let { VocalEnvelope(it, 10) }
    val lines = raw.getValue("lines").jsonArray.map { it.jsonObject }.toMutableList()
    val singing = lines.indices.filter { lines[it]["isMetadataLine"]?.jsonPrimitive?.boolean != true }
    var previousEnd = 0L
    var total = 0.0
    for ((position, index) in singing.withIndex()) {
        val line = lines[index]
        val words = line.words()
        val pauses = line.getValue("pauseAfter").jsonArray.map { it.jsonPrimitive.boolean }
        val next = singing.getOrNull(position + 1)?.let { lines[it] }
        val anchor = words.firstOrNull()?.startMs ?: line.time("startMs")
        val nextHit = next?.get("cells")?.jsonArray?.firstOrNull()?.jsonObject?.time("startMs")
        val limit = if (nextHit != null && nextHit > anchor + 250) nextHit
            else maxOf(line.time("startMs") + 300, next?.time("startMs") ?: (line.time("endMs") + 1_200))
        // Existing word-timed vocals are anchors, not new alignment targets. A retry's
        // wider window must not push generated words over an untouched neighbour.
        val start = maxOf(previousEnd, line["lowerBoundMs"]?.jsonPrimitive?.long ?: 0L)
        val stop = minOf(duration, line["upperBoundMs"]?.jsonPrimitive?.long ?: duration)
        require(start in 0..stop) { "已有逐字时间与待生成行重叠，请检查原歌词。" }
        val cap = minOf(stop, maxOf(limit, start + 100, anchor + 250))
        val timed = words.constrain(start, cap)
        for (i in timed.indices) {
            val word = timed[i]
            val until = timed.getOrNull(i + 1)?.startMs ?: cap
            val end = maxOf(word.endMs, minOf(until, word.startMs + 40))
            timed[i] = word.copy(endMs = rms.extend(end, until, i == timed.lastIndex, pauses.getOrNull(i) == true))
        }
        smoothSyllables(timed, pauses)
        if (onsets != null) for (i in timed.indices) {
            val word = timed[i]
            if (i == 0 || word.startMs - timed[i - 1].endMs >= 150) timed[i] = word.copy(startMs = onsets.onset(word))
        }
        val confidence = rms.confidence(timed, line.getValue("confidence").jsonPrimitive.double)
        total += confidence
        if (timed.isNotEmpty()) previousEnd = timed.last().endMs
        lines[index] = buildJsonObject {
            line.forEach { (key, value) -> if (key != "pauseAfter") put(key, value) }
            put("confidence", confidence)
            if (timed.isNotEmpty()) {
                put("startMs", timed.first().startMs)
                put("endMs", timed.last().endMs)
                put("cells", JsonArray(timed.map { word ->
                    buildJsonObject {
                        put("text", word.text)
                        put("startMs", word.startMs)
                        put("endMs", word.endMs)
                    }
                }))
            }
        }
    }
    return buildJsonObject {
        raw.forEach { (key, value) -> if (key !in setOf("rms", "onsetRms", "audioDurationMs")) put(key, value) }
        put("lines", JsonArray(lines))
        put("overallConfidence", if (singing.isEmpty()) 0.0 else round(total / singing.size * 10) / 10)
    }
}

private fun JsonObject.time(field: String) = getValue(field).jsonPrimitive.long.coerceIn(0, Int.MAX_VALUE.toLong())

private fun JsonObject.words() = getValue("cells").jsonArray.map {
    val cell = it.jsonObject
    LyricWord(cell.time("startMs"), cell.time("endMs"), cell.getValue("text").jsonPrimitive.content)
}

/** Retain room for the final syllables when a model window straddles the next line. */
private fun List<LyricWord>.constrain(from: Long, to: Long): MutableList<LyricWord> {
    if (isEmpty()) return mutableListOf()
    require(to - from >= size) { "逐字时间超出可用音频范围，请检查原歌词时间。" }
    val guard = minOf(60, (to - from) / size)
    var cursor = from
    return mapIndexedTo(mutableListOf()) { i, word ->
        val latest = to - guard * (size - i)
        val start = word.startMs.coerceIn(cursor, latest)
        cursor = word.endMs.coerceIn(start + 1, latest + guard)
        word.copy(startMs = start, endMs = cursor)
    }
}

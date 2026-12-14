package com.spw.lyrics.timing

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

internal data class WorkerEndpoint(
    val host: String,
    val port: Int,
    val token: String,
    val device: String
)

internal data class ModelDownloadStatus(
    val active: Boolean = false,
    val modelId: String = "",
    val label: String = "",
    val percent: Int = 0,
    val downloadedMb: Double = 0.0,
    val totalMb: Double = 0.0,
    val speedMbPerSec: Double = 0.0,
    val error: String? = null
)

internal data class ModelCatalogItem(
    val id: String,
    val kind: String,
    val name: String,
    val description: String,
    val sizeMb: Int,
    val vramHint: String,
    val recommended: Boolean,
    val downloaded: Boolean
)

internal data class ModelCatalogSnapshot(
    val gpuName: String = "",
    val vramMb: Int = 0,
    val device: String = "",
    val recommendedAlignId: String = "fp16",
    val selectedAlignId: String = "fp16",
    val items: List<ModelCatalogItem> = emptyList(),
    val modelDownload: ModelDownloadStatus = ModelDownloadStatus()
)

internal data class WorkerHealth(
    val online: Boolean,
    val version: String = "",
    val device: String = "",
    val gpuName: String = "",
    val vramMb: Int = 0,
    val busy: Boolean = false,
    val message: String = "引擎离线",
    val modelDownload: ModelDownloadStatus = ModelDownloadStatus()
)

internal data class WorkerTaskProgress(
    val taskId: String,
    val status: String,
    val stage: String,
    val progress: Int,
    val overallConfidence: Float = 0f,
    val engineInfo: String = "",
    val document: AlignedLyricsDocument? = null,
    val error: String? = null,
    val modelDownload: ModelDownloadStatus = ModelDownloadStatus()
) {
    fun stageDisplayName(): String = when (stage) {
        "queued" -> "排队中"
        "decoding" -> "解码音频"
        "waiting_model" -> "等待模型下载"
        "downloading_vocal_model" -> "等待人声模型"
        "separating" -> "分离人声"
        "downloading_align_model" -> "等待对齐模型"
        "aligning" -> "逐字对齐"
        "postprocessing" -> "延展与评分"
        "done" -> "已完成"
        "cancelled" -> "已取消"
        "failed" -> "失败"
        else -> stage
    }
}

/**
 * 本地 Sidecar 对齐引擎 HTTP JSON 客户端。
 * 严格使用 java.net.HttpURLConnection + Proxy.NO_PROXY（禁系统代理、禁 jdk.httpserver）。
 */
internal class AlignmentWorkerClient(
    private val discoveryPath: Path = TimingLog.dataDir().resolve("worker.json")
) {
    fun readEndpoint(): WorkerEndpoint? {
        if (!Files.isRegularFile(discoveryPath)) return null
        val obj = runCatching {
            JSONObject(Files.readString(discoveryPath, StandardCharsets.UTF_8))
        }.getOrNull() ?: return null
        if (!obj.optBoolean("running", false)) return null
        val port = obj.optInt("port", 0)
        val token = obj.optString("token", "")
        if (port !in 1..65535 || token.isBlank()) return null
        val host = obj.optString("host", "127.0.0.1").ifBlank { "127.0.0.1" }
        val device = obj.optString("device", "")
        return WorkerEndpoint(host = host, port = port, token = token, device = device)
    }

    fun checkHealth(): WorkerHealth {
        val ep = readEndpoint() ?: return WorkerHealth(online = false, message = "引擎未启动")
        return runCatching {
            val (code, body) = request(ep, "GET", "/health", null, timeoutMs = 2_500)
            if (code != 200) {
                return WorkerHealth(online = false, message = "引擎响应异常（HTTP $code）")
            }
            val json = JSONObject(body)
            val device = json.optString("device", ep.device).ifBlank { "CPU" }
            val gpuName = json.optString("gpuName", "")
            val vramMb = json.optInt("vramMb", 0)
            val busy = json.optBoolean("busy", false)
            val version = json.optString("version", "")
            WorkerHealth(
                online = true,
                version = version,
                device = device,
                gpuName = gpuName,
                vramMb = vramMb,
                busy = busy,
                message = "引擎在线 · $device",
                modelDownload = parseModelDownload(json.optJSONObject("modelDownload"))
            )
        }.getOrElse {
            WorkerHealth(online = false, message = "引擎离线")
        }
    }

    fun fetchModelCatalog(): Result<ModelCatalogSnapshot> = runCatching {
        val ep = readEndpoint() ?: error("本地引擎未运行")
        val (code, body) = request(ep, "GET", "/models", null, timeoutMs = 4_000)
        if (code != 200) error("获取模型列表失败（HTTP $code）")
        val json = JSONObject(body)
        val itemsArr = json.optJSONArray("items") ?: JSONArray()
        val items = ArrayList<ModelCatalogItem>(itemsArr.length())
        for (i in 0 until itemsArr.length()) {
            val it = itemsArr.optJSONObject(i) ?: continue
            items += ModelCatalogItem(
                id = it.optString("id", ""),
                kind = it.optString("kind", "align"),
                name = it.optString("name", ""),
                description = it.optString("description", ""),
                sizeMb = it.optInt("sizeMb", 0),
                vramHint = it.optString("vramHint", ""),
                recommended = it.optBoolean("recommended", false),
                downloaded = it.optBoolean("downloaded", false)
            )
        }
        ModelCatalogSnapshot(
            gpuName = json.optString("gpuName", ""),
            vramMb = json.optInt("vramMb", 0),
            device = json.optString("device", ""),
            recommendedAlignId = json.optString("recommendedAlignId", "fp16"),
            selectedAlignId = json.optString("selectedAlignId", "fp16"),
            items = items,
            modelDownload = parseModelDownload(json.optJSONObject("modelDownload"))
        )
    }

    fun startModelDownload(modelId: String): Result<Unit> = runCatching {
        val ep = readEndpoint() ?: error("本地引擎未运行")
        val payload = JSONObject().put("modelId", modelId)
        val (code, body) = request(ep, "POST", "/models/download", payload.toString(), timeoutMs = 6_000)
        if (code !in 200..299) {
            val errMsg = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty()
            error(errMsg.ifBlank { "启动下载失败（HTTP $code）" })
        }
    }

    fun cancelModelDownload(): Boolean = runCatching {
        val ep = readEndpoint() ?: return false
        val (code, _) = request(ep, "POST", "/models/download/cancel", "{}", timeoutMs = 3_000)
        code == 200
    }.getOrDefault(false)

    fun requestShutdown(): Boolean = runCatching {
        val ep = readEndpoint() ?: return false
        val (code, _) = request(ep, "POST", "/shutdown", "{}", timeoutMs = 2_000)
        code == 200
    }.getOrDefault(false)

    fun submitAlign(
        audioPath: String,
        document: AlignedLyricsDocument,
        vocalSeparation: Boolean,
        globalOffset: Boolean,
        languageHint: String? = null,
        modelVariant: String = "auto"
    ): Result<String> = runCatching {
        val ep = readEndpoint() ?: error("对齐引擎未启动，请先启动 local worker")
        val payload = JSONObject()
            .put("audioPath", audioPath)
            .put("vocalSeparation", vocalSeparation)
            .put("globalOffset", globalOffset)
            .put("modelVariant", modelVariant.ifBlank { "auto" })
            .put("document", encodeDocument(document))
        if (!languageHint.isNullOrBlank()) {
            payload.put("languageHint", languageHint)
        }
        val (code, body) = request(ep, "POST", "/align", payload.toString(), timeoutMs = 10_000)
        if (code !in 200..299) {
            val errMsg = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty()
            error("提交对齐任务失败（HTTP $code）：$errMsg")
        }
        JSONObject(body).getString("taskId")
    }

    fun pollTask(taskId: String): Result<WorkerTaskProgress> = runCatching {
        val ep = readEndpoint() ?: error("对齐引擎连接中断")
        val (code, body) = request(ep, "GET", "/tasks/$taskId", null, timeoutMs = 5_000)
        if (code != 200) {
            error("查询任务状态失败（HTTP $code）")
        }
        parseTaskProgress(JSONObject(body))
    }

    fun cancelTask(taskId: String): Boolean = runCatching {
        val ep = readEndpoint() ?: return false
        val (code, _) = request(ep, "POST", "/tasks/$taskId/cancel", "{}", timeoutMs = 2_500)
        code == 200
    }.getOrDefault(false)

    fun alignBlocking(
        audioPath: String,
        document: AlignedLyricsDocument,
        vocalSeparation: Boolean,
        globalOffset: Boolean,
        modelVariant: String = "auto",
        cancelFlag: AtomicBoolean,
        onProgress: (WorkerTaskProgress) -> Unit = {}
    ): Result<AlignedLyricsDocument> = runCatching {
        val taskId = submitAlign(
            audioPath = audioPath,
            document = document,
            vocalSeparation = vocalSeparation,
            globalOffset = globalOffset,
            modelVariant = modelVariant
        ).getOrThrow()
        while (true) {
            if (cancelFlag.get() || Thread.currentThread().isInterrupted) {
                cancelTask(taskId)
                error("对齐任务已取消")
            }
            val status = pollTask(taskId).getOrThrow()
            onProgress(status)
            when (status.status) {
                "done" -> return@runCatching status.document ?: error("引擎未返回对齐结果")
                "failed" -> error(status.error ?: "对齐推理失败")
                "cancelled" -> error("对齐任务已取消")
            }
            Thread.sleep(250L)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private fun request(
        ep: WorkerEndpoint,
        method: String,
        path: String,
        jsonBody: String?,
        timeoutMs: Int
    ): Pair<Int, String> {
        val url = URI("http://${ep.host}:${ep.port}$path").toURL()
        val conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("Authorization", "Bearer ${ep.token}")
        conn.setRequestProperty("Accept", "application/json")
        if (jsonBody != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val bytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        internal fun encodeDocument(doc: AlignedLyricsDocument): JSONObject {
            val headersObj = JSONObject()
            doc.headers.forEach { (k, v) -> headersObj.put(k, v) }
            val linesArr = JSONArray()
            for (line in doc.lines) {
                val cellsArr = JSONArray()
                for (cell in line.cells) {
                    cellsArr.put(
                        JSONObject()
                            .put("startMs", cell.startMs)
                            .put("endMs", cell.endMs)
                            .put("text", cell.text)
                    )
                }
                linesArr.put(
                    JSONObject()
                        .put("startMs", line.startMs)
                        .put("endMs", line.endMs)
                        .put("cells", cellsArr)
                        .put("translations", JSONArray(line.translations))
                        .put("romanizations", JSONArray(line.romanizations))
                        .put("confidence", line.confidence.toDouble())
                        .put("isMetadataLine", line.isMetadataLine)
                )
            }
            return JSONObject()
                .put("headers", headersObj)
                .put("lines", linesArr)
        }

        internal fun parseModelDownload(obj: JSONObject?): ModelDownloadStatus {
            if (obj == null) return ModelDownloadStatus()
            return ModelDownloadStatus(
                active = obj.optBoolean("active", false),
                modelId = obj.optString("modelId", ""),
                label = obj.optString("label", ""),
                percent = obj.optInt("percent", 0).coerceIn(0, 100),
                downloadedMb = obj.optDouble("downloadedMb", 0.0),
                totalMb = obj.optDouble("totalMb", 0.0),
                speedMbPerSec = obj.optDouble("speedMbPerSec", 0.0),
                error = obj.optString("error", "").takeIf { it.isNotBlank() && it != "null" }
            )
        }

        internal fun parseTaskProgress(json: JSONObject): WorkerTaskProgress {
            val docObj = json.optJSONObject("document")
            val parsedDoc = docObj?.let(::decodeDocument)
            return WorkerTaskProgress(
                taskId = json.optString("taskId", ""),
                status = json.optString("status", "unknown"),
                stage = json.optString("stage", "unknown"),
                progress = json.optInt("progress", 0),
                overallConfidence = json.optDouble("overallConfidence", parsedDoc?.overallConfidence?.toDouble() ?: 0.0).toFloat(),
                engineInfo = json.optString("engineInfo", parsedDoc?.engineInfo.orEmpty()),
                document = parsedDoc,
                error = json.optString("error", "").takeIf { it.isNotBlank() && it != "null" },
                modelDownload = parseModelDownload(json.optJSONObject("modelDownload"))
            )
        }

        internal fun decodeDocument(obj: JSONObject): AlignedLyricsDocument {
            val headersObj = obj.optJSONObject("headers")
            val headers = linkedMapOf<String, String>()
            if (headersObj != null) {
                for (k in headersObj.keys()) {
                    headers[k] = headersObj.optString(k, "")
                }
            }
            val linesArr = obj.optJSONArray("lines") ?: JSONArray()
            val lines = ArrayList<AlignedLyricsLine>(linesArr.length())
            for (i in 0 until linesArr.length()) {
                val lObj = linesArr.optJSONObject(i) ?: continue
                val cellsArr = lObj.optJSONArray("cells") ?: JSONArray()
                val cells = ArrayList<WordCell>(cellsArr.length())
                for (j in 0 until cellsArr.length()) {
                    val cObj = cellsArr.optJSONObject(j) ?: continue
                    cells += WordCell(
                        startMs = cObj.optLong("startMs", 0L),
                        endMs = cObj.optLong("endMs", 0L),
                        text = cObj.optString("text", "")
                    )
                }
                val translations = jsonArrayToStrings(lObj.optJSONArray("translations"))
                val romanizations = jsonArrayToStrings(lObj.optJSONArray("romanizations"))
                lines += AlignedLyricsLine(
                    startMs = lObj.optLong("startMs", 0L),
                    endMs = lObj.optLong("endMs", 0L),
                    cells = cells,
                    translations = translations,
                    romanizations = romanizations,
                    confidence = lObj.optDouble("confidence", 100.0).toFloat(),
                    isMetadataLine = lObj.optBoolean("isMetadataLine", false)
                )
            }
            return AlignedLyricsDocument(
                headers = headers,
                lines = lines,
                overallConfidence = obj.optDouble("overallConfidence", 100.0).toFloat(),
                engineInfo = obj.optString("engineInfo", "")
            )
        }

        private fun jsonArrayToStrings(arr: JSONArray?): List<String> {
            if (arr == null || arr.length() == 0) return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "")
                if (s.isNotEmpty()) out += s
            }
            return out
        }
    }
}

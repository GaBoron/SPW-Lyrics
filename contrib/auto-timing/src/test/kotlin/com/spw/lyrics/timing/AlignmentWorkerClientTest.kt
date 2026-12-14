package com.spw.lyrics.timing

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AlignmentWorkerClientTest {
    @Test
    fun `round-trips document and talks to loopback server socket with bearer auth`() {
        val dir = testScratchDir("worker-client")
        val discovery = dir.resolve("worker.json")
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val token = "unit-test-token"
        Files.writeString(
            discovery,
            JSONObject()
                .put("running", true)
                .put("host", "127.0.0.1")
                .put("port", port)
                .put("token", token)
                .put("device", "DirectML")
                .toString(),
            StandardCharsets.UTF_8
        )

        val running = AtomicBoolean(true)
        var polls = 0
        val stubThread = Thread {
            while (running.get()) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                sock.use { s ->
                    val input = s.getInputStream()
                    val requestLine = readAsciiLine(input).orEmpty()
                    var contentLength = 0
                    var authHeader = ""
                    while (true) {
                        val h = readAsciiLine(input) ?: break
                        if (h.isEmpty()) break
                        if (h.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
                        } else if (h.startsWith("Authorization:", ignoreCase = true)) {
                            authHeader = h.substringAfter(':').trim()
                        }
                    }
                    if (contentLength > 0) {
                        input.readNBytes(contentLength)
                    }
                    val respBody = when {
                        authHeader != "Bearer $token" -> """{"error":"Unauthorized"}"""
                        requestLine.startsWith("GET /health ") ->
                            """{"status":"ok","version":"0.1.0","device":"DirectML","busy":false}"""
                        requestLine.startsWith("POST /align ") ->
                            """{"taskId":"t1","status":"queued","stage":"queued","progress":0}"""
                        requestLine.startsWith("GET /tasks/t1 ") -> {
                            polls++
                            if (polls == 1) {
                                """{"taskId":"t1","status":"running","stage":"aligning","progress":65}"""
                            } else {
                                """{"taskId":"t1","status":"done","stage":"done","progress":100,"overallConfidence":92.5,"engineInfo":"MMS-FA (DirectML)","document":{"headers":{"ti":"Test"},"lines":[{"startMs":1000,"endMs":1800,"cells":[{"startMs":1000,"endMs":1400,"text":"你"},{"startMs":1400,"endMs":1800,"text":"好"}],"translations":["Hello"],"romanizations":[],"confidence":92.5,"isMetadataLine":false}],"overallConfidence":92.5,"engineInfo":"MMS-FA (DirectML)"}}"""
                            }
                        }
                        else -> """{"error":"Not found"}"""
                    }
                    val code = if (authHeader != "Bearer $token") "401 Unauthorized"
                    else if (requestLine.startsWith("POST /align ")) "202 Accepted"
                    else "200 OK"
                    val bytes = respBody.toByteArray(StandardCharsets.UTF_8)
                    val headers = "HTTP/1.1 $code\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(headers.toByteArray(StandardCharsets.UTF_8))
                    s.getOutputStream().write(bytes)
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = AlignmentWorkerClient(discovery)
            val health = client.checkHealth()
            assertTrue(health.online)
            assertEquals("DirectML", health.device)

            val inputDoc = AlignedLyricsDocument(
                headers = linkedMapOf("ti" to "Test"),
                lines = listOf(
                    AlignedLyricsLine(1000L, 2000L, listOf(WordCell(1000L, 2000L, "你好")), translations = listOf("Hello"))
                )
            )
            val stages = mutableListOf<String>()
            val result = client.alignBlocking(
                audioPath = "C:/demo.flac",
                document = inputDoc,
                vocalSeparation = true,
                globalOffset = true,
                cancelFlag = AtomicBoolean(false),
                onProgress = { stages += "${it.stage}:${it.progress}" }
            ).getOrThrow()

            assertEquals(92.5f, result.overallConfidence)
            assertEquals("MMS-FA (DirectML)", result.engineInfo)
            assertEquals(listOf("你", "好"), result.lines.single().cells.map { it.text })
            assertEquals(listOf("Hello"), result.lines.single().translations)
            assertTrue(stages.any { it == "aligning:65" })
        } finally {
            running.set(false)
            runCatching { server.close() }
            stubThread.join(1000)
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (baos.size() == 0) null else baos.toString(StandardCharsets.UTF_8)
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString(StandardCharsets.UTF_8)
    }
}

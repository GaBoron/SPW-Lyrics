package com.spw.lyrics.timing

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AlignmentWorkerManagerTest {
    @Test
    fun `managed worker extracts the correct decoder and keeps explicit overrides`() {
        val os = System.getProperty("os.name").lowercase()
        if (System.getProperty("os.arch").lowercase() !in setOf("amd64", "x86_64") ||
            !(os.startsWith("windows") || os == "linux")
        ) return

        val dir = testScratchDir("worker-decoder")
        val manager = AlignmentWorkerManager(AlignmentWorkerClient(dir.resolve("worker.json")), dir)
        val env = mutableMapOf("PATH" to "", "FFMPEG_PATH" to dir.resolve("missing").toString())
        manager.configureDecoder(env)
        val executable = Path.of(env.getValue("SPW_LT_BUNDLED_FFMPEG"))
        assertTrue(executable.startsWith(dir.toAbsolutePath().resolve("ffmpeg")))
        assertTrue(Files.isExecutable(executable))
        assertTrue("FFMPEG_PATH" !in env)
        val probe = ProcessBuilder(executable.toString(), "-version")
            .redirectErrorStream(true).start()
        assertTrue(probe.inputStream.bufferedReader().use { it.readText() }.contains("ffmpeg version"))
        assertEquals(0, probe.waitFor())

        val java = ProcessHandle.current().info().command().orElseThrow()
        env["FFMPEG_PATH"] = java
        manager.configureDecoder(env)
        assertEquals(java, env["FFMPEG_PATH"])
        assertTrue("SPW_LT_BUNDLED_FFMPEG" !in env)
    }

    @Test
    fun `extracts bundled worker manifest and preserves existing venv on upgrade`() {
        val dataDir = testScratchDir("worker-manager-extract")
        val client = AlignmentWorkerClient(dataDir.resolve("worker.json"))
        val manager = AlignmentWorkerManager(
            workerClient = client,
            dataDir = dataDir,
            pluginVersion = "0.1.0-alpha.1"
        )

        val fakeVenvMarker = manager.workerDir.resolve(".venv/Scripts/pythonw.exe")
        Files.createDirectories(fakeVenvMarker.parent)
        Files.writeString(fakeVenvMarker, "stub", StandardCharsets.UTF_8)

        val count = manager.extractBundledWorkerIfNeeded()
        assertTrue(count >= 8, "Expected at least 8 bundled worker files, got $count")
        assertTrue(Files.isRegularFile(manager.workerDir.resolve("pyproject.toml")))
        assertTrue(Files.isRegularFile(manager.workerDir.resolve("uv.lock")))
        assertTrue(Files.isRegularFile(manager.workerDir.resolve("src/spw_lyrics_worker/server.py")))
        assertTrue(Files.isRegularFile(fakeVenvMarker), "Existing .venv must be preserved across extraction")

        val upgradedManager = AlignmentWorkerManager(
            workerClient = client,
            dataDir = dataDir,
            pluginVersion = "0.1.0-alpha.2"
        )
        assertEquals(count, upgradedManager.extractBundledWorkerIfNeeded())
        assertTrue(Files.isRegularFile(fakeVenvMarker))
    }
}

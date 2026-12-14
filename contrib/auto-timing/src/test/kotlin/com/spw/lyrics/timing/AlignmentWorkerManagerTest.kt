package com.spw.lyrics.timing

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AlignmentWorkerManagerTest {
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

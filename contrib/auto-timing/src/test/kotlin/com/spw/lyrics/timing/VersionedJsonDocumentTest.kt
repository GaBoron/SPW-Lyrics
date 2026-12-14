package com.spw.lyrics.timing

import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class VersionedJsonDocumentTest {
    @Test
    fun `preserves corrupt and unsupported version files without overwriting`() {
        val dir = testScratchDir("versioned-json")

        val missingDoc = VersionedJsonDocument(dir.resolve("missing.json"), maximumVersion = 1)
        assertIs<JsonLoadResult.Missing>(missingDoc.load())
        missingDoc.initializeIfMissing(JSONObject().put("schemaVersion", 1).put("ok", true))
        val loaded = missingDoc.load()
        assertIs<JsonLoadResult.Loaded>(loaded)
        assertEquals(true, loaded.value.getBoolean("ok"))

        val corruptPath = dir.resolve("corrupt.json")
        Files.writeString(corruptPath, "{not-valid-json")
        val corruptDoc = VersionedJsonDocument(corruptPath, maximumVersion = 1)
        assertIs<JsonLoadResult.Corrupt>(corruptDoc.load())
        assertFailsWith<IllegalStateException> {
            corruptDoc.write(JSONObject().put("schemaVersion", 1))
        }
        assertEquals("{not-valid-json", Files.readString(corruptPath))

        val futurePath = dir.resolve("future.json")
        Files.writeString(futurePath, """{"schemaVersion":99,"future":1}""")
        val futureDoc = VersionedJsonDocument(futurePath, maximumVersion = 1)
        val futureRes = futureDoc.load()
        assertIs<JsonLoadResult.UnsupportedVersion>(futureRes)
        assertEquals(99, futureRes.version)
        assertFailsWith<IllegalStateException> {
            futureDoc.write(JSONObject().put("schemaVersion", 1))
        }
        assertEquals("""{"schemaVersion":99,"future":1}""", Files.readString(futurePath))
    }
}

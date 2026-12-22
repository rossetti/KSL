package ksl.service.store

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Instant

/**
 *  A result store written by R1.9 still reads: its `result.json` holds the creation time as the ISO-8601 string
 *  R1.9 wrote (with microseconds, as the suite writes them), which reads as the same instant and is written back
 *  as the same string.
 */
class ResultStoreCompatibilityTest {

    private fun storeWithFixture(): Path {
        val dir = Files.createTempDirectory("rs-r19")
        val entry = Files.createDirectories(dir.resolve(FIXTURE_ID))
        val text = requireNotNull(javaClass.getResource("/r19-result-store/$FIXTURE_ID/result.json")).readText()
        Files.writeString(entry.resolve("result.json"), text)
        return dir
    }

    @Test
    @DisplayName("A result.json written by R1.9 reads, with its creation time")
    fun readsAnR19Result() {
        val dir = storeWithFixture()
        try {
            val stored = ResultStore(dir).get(FIXTURE_ID)
            assertNotNull(stored, "the R1.9 result reads")
            stored!!
            assertEquals(ResultKind.FIT, stored.kind)
            assertEquals(Instant.parse(CREATED_AT), stored.createdAt)
            assertEquals("Gamma", stored.payload.jsonObject["recommendedFamilyId"]!!.jsonPrimitive.content)
            val again = Json.encodeToString(StoredResult.serializer(), stored)
            assertEquals(CREATED_AT, Json.parseToJsonElement(again).jsonObject["createdAt"]!!.jsonPrimitive.content)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private companion object {
        const val FIXTURE_ID = "r19fixture"
        const val CREATED_AT = "2026-06-17T17:53:39.413427Z"
    }
}

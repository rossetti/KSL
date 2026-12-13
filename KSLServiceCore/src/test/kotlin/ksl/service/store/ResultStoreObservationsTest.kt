package ksl.service.store

import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A batch result's per-replication values are kept beside the result, not inside it: a large batch's values
 * outweigh its statistics many times over, and everything that reads a result (a reply, a projection, the
 * memory tier) needs the statistics only. The values are read back only when a comparison asks for them.
 */
class ResultStoreObservationsTest {

    private fun batch(id: String, reps: Int) = StoredResult(
        resultId = id,
        kind = ResultKind.RUN,
        createdAt = Clock.System.now(),
        request = buildJsonObject { put("model", "MM1") },
        payload = buildJsonObject {
            put("type", "batch")
            putJsonArray("items") {
                for (name in listOf("A", "B")) add(buildJsonObject {
                    put("itemName", name)
                    putJsonArray("responses") { add(buildJsonObject { put("name", "Wait"); put("average", 1.5) }) }
                    putJsonObject("replicationObservations") {
                        putJsonArray("Wait") { repeat(reps) { add(it.toDouble()) } }
                    }
                    put("numReplications", reps)
                })
            }
        },
    )

    @Test
    fun aStoredBatchKeepsItsObservationsBesideTheResult() {
        val root = Files.createTempDirectory("rs-obs")
        val store = ResultStore(root)
        val retained = store.put(batch("b1", 50))
        assertFalse("replicationObservations" in retained.payload.toString(), "the retained result holds statistics only")
        assertFalse("replicationObservations" in Files.readString(root.resolve("b1").resolve("result.json")))
        assertFalse("replicationObservations" in ResultStore(root).get("b1")!!.payload.toString(), "nor does a read from disk")
        val full = assertNotNull(store.payloadWithObservations("b1"))
        val first = full.jsonObject["items"]!!.jsonArray[0].jsonObject["replicationObservations"]!!.jsonObject
        assertEquals(50, first["Wait"]!!.jsonArray.size, "a comparison gets every replication back")
    }

    @Test
    fun splittingAnOlderResultKeepsItsAgeForEviction() {
        val root = Files.createTempDirectory("rs-age")
        val dir = Files.createDirectories(root.resolve("old"))
        Files.writeString(dir.resolve("result.json"), Json { encodeDefaults = true }.encodeToString(StoredResult.serializer(), batch("old", 5)))
        val age = java.nio.file.attribute.FileTime.fromMillis(1_000_000_000_000)
        Files.setLastModifiedTime(dir, age)
        ResultStore(root).get("old")
        assertEquals(age, Files.getLastModifiedTime(dir), "a read is not a new result")
    }

    @Test
    fun valuesLeftWithoutTheirResultAreSweptLikeAResult() {
        // A process stopped between writing the values and the result leaves the values alone; the retention
        // sweep must still count and evict them.
        val root = Files.createTempDirectory("rs-orphan")
        val orphan = Files.createDirectories(root.resolve("orphan"))
        Files.writeString(orphan.resolve("observations.json"), "[]")
        Files.setLastModifiedTime(orphan, java.nio.file.attribute.FileTime.fromMillis(1))
        val store = ResultStore(root, maxDiskEntries = 1)
        store.put(batch("new", 5))
        assertFalse(Files.exists(orphan), "the oldest entry, the orphan, is evicted")
        assertTrue(Files.exists(root.resolve("new").resolve("result.json")))
    }

    @Test
    fun aResultStoredWithItsObservationsInsideIsSplitWhenRead() {
        // A result written before the values moved out: read, it is split, and the values are still there.
        val root = Files.createTempDirectory("rs-legacy")
        val dir = Files.createDirectories(root.resolve("old"))
        val json = Json { encodeDefaults = true }
        Files.writeString(dir.resolve("result.json"), json.encodeToString(StoredResult.serializer(), batch("old", 20)))
        val store = ResultStore(root)
        assertFalse("replicationObservations" in store.get("old")!!.payload.toString())
        assertFalse("replicationObservations" in Files.readString(dir.resolve("result.json")), "the file is rewritten without them")
        val items = store.payloadWithObservations("old")!!.jsonObject["items"]!!.jsonArray
        assertTrue(items.all { (it.jsonObject["replicationObservations"] as JsonObject)["Wait"]!!.jsonArray.size == 20 })
    }
}

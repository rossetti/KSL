/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.service.capability.results

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ksl.examples.book.appendixD.GIGcQueue
import ksl.service.capability.dbanalysis.DbQueryResult
import ksl.service.capability.run.dto.BatchItemDto
import ksl.service.capability.run.dto.OrchestratorSummaryDto
import ksl.service.capability.run.dto.ResponseStatDto
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore
import ksl.service.store.StoredResult
import ksl.simulation.Model
import ksl.utilities.io.dbutil.KSLDatabase
import ksl.utilities.io.dbutil.KSLDatabaseObserver
import ksl.utilities.io.report.extensions.MCBDirection
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The read service answers every read of a stored result and of its database: payloads and the responses and
 * design points in them, the listing, the no-database answers from a stored batch, and opened external databases.
 */
class ResultReadServiceTest {

    private val json = Json { encodeDefaults = true; allowSpecialFloatingPointValues = true }

    private class Fixture(root: Path) {
        val resultStore = ResultStore(root.resolve("results"))
        val artifactStore = ArtifactStore(root.resolve("runs"))
        val reads = ResultReadService(resultStore, artifactStore)
    }

    private fun store(f: Fixture, id: String, kind: ResultKind, payload: kotlinx.serialization.json.JsonElement) {
        f.resultStore.put(StoredResult(id, kind, Clock.System.now(), buildJsonObject {}, payload))
    }

    private val single: JsonObject = buildJsonObject {
        put("type", "completed")
        put("responses", buildJsonArray {
            add(buildJsonObject { put("name", "Wait"); put("average", 2.0) })
            add(buildJsonObject { put("name", "Busy"); put("average", 0.5) })
        })
    }

    /** A two-item batch whose items differ in their per-replication values, so a comparison has a best. */
    private fun batch(): RunResultDto.BatchCompleted {
        val now = Clock.System.now()
        fun item(name: String, shift: Double) = BatchItemDto(
            itemName = name,
            responses = listOf(ResponseStatDto(name = "Wait", count = 5.0, average = 2.0 + shift)),
            replicationObservations = mapOf("Wait" to List(5) { 2.0 + shift + 0.1 * it }),
            numReplications = 5,
        )
        return RunResultDto.BatchCompleted(
            OrchestratorSummaryDto("r", "batch", 2, 2, 0, now, now),
            listOf(item("A", 0.0), item("B", 3.0)),
        )
    }

    private fun storeBatch(f: Fixture, id: String) =
        store(f, id, ResultKind.BATCH, json.encodeToJsonElement(RunResultDto.serializer(), batch()))

    @Test
    @DisplayName("a payload is read whole or narrowed to named fields, and an unknown id is named")
    fun payloadReads(@TempDir root: Path) {
        val f = Fixture(root)
        store(f, "run", ResultKind.RUN, single)
        assertEquals(single, assertIs<ResultRead.Found<JsonObject>>(f.reads.payload("run")).value)
        val narrowed = assertIs<ResultRead.Found<JsonObject>>(f.reads.payload("run", setOf("type"))).value
        assertEquals(setOf("type"), narrowed.keys)
        val unknown = assertIs<ResultRead.UnknownResult>(f.reads.payload("nope"))
        assertEquals("no retained result 'nope'", unknown.message)
    }

    @Test
    @DisplayName("responses are read from a single run or a batch's first item, and a missing one is named")
    fun responseReads(@TempDir root: Path) {
        val f = Fixture(root)
        store(f, "run", ResultKind.RUN, single)
        storeBatch(f, "batch")
        assertEquals(listOf("Wait", "Busy"), assertIs<ResultRead.Found<List<String>>>(f.reads.responseNames("run")).value)
        assertEquals(listOf("Wait"), assertIs<ResultRead.Found<List<String>>>(f.reads.responseNames("batch")).value)
        val busy = assertIs<ResultRead.Found<JsonObject>>(f.reads.response("run", "Busy")).value
        assertEquals("0.5", busy["average"]!!.jsonPrimitive.content)
        assertEquals(
            "no response 'Idle' in result 'run'",
            assertIs<ResultRead.NoSuchResponse>(f.reads.response("run", "Idle")).message,
        )
        assertIs<ResultRead.UnknownResult>(f.reads.response("nope", "Wait"))
        assertIs<ResultRead.UnknownResult>(f.reads.responseNames("nope"))
    }

    @Test
    @DisplayName("a design point is read by index, and a single run or an index out of range is named")
    fun designPointReads(@TempDir root: Path) {
        val f = Fixture(root)
        store(f, "run", ResultKind.RUN, single)
        storeBatch(f, "batch")
        val b = assertIs<ResultRead.Found<JsonObject>>(f.reads.designPoint("batch", 1)).value
        assertEquals("B", b["itemName"]!!.jsonPrimitive.content)
        assertEquals("result 'run' is not a batch", assertIs<ResultRead.NotABatch>(f.reads.designPoint("run", 0)).message)
        assertEquals(
            "design-point index 2 out of range (0..1)",
            assertIs<ResultRead.OutOfRange>(f.reads.designPoint("batch", 2)).message,
        )
        assertIs<ResultRead.UnknownResult>(f.reads.designPoint("nope", 0))
    }

    @Test
    @DisplayName("the listing shows each stored result's kind and whether it succeeded")
    fun listing(@TempDir root: Path) {
        val f = Fixture(root)
        storeBatch(f, "batch")
        store(f, "failed", ResultKind.RUN, json.encodeToJsonElement(RunResultDto.serializer(), RunResultDto.Failed("Error", "boom")))
        val rows = f.reads.results().associateBy { it.resultId }
        assertEquals(setOf("batch", "failed"), rows.keys)
        assertEquals(ResultKind.BATCH, rows["batch"]!!.kind)
        assertTrue(rows["batch"]!!.succeeded)
        assertFalse(rows["failed"]!!.succeeded)
    }

    @Test
    @DisplayName("a batch with no database answers a summary and a comparison from itself")
    fun noDatabaseAnswersFromTheBatch(@TempDir root: Path) {
        val f = Fixture(root)
        storeBatch(f, "batch")
        val summary = assertIs<DbQueryResult.Json>(f.reads.dbSummary("batch", "B"))
        val rows = Json.parseToJsonElement(summary.payload).jsonArray
        assertEquals("5.0", rows.single().jsonObject["average"]!!.jsonPrimitive.content)
        assertEquals(DbQueryResult.NoDatabase, f.reads.dbSummary("batch", "C"), "no item of that name")
        val compare = assertIs<DbQueryResult.Json>(f.reads.dbCompare("batch", "Wait"))
        assertTrue(Json.parseToJsonElement(compare.payload).jsonObject["intervals"]!!.jsonArray.isNotEmpty())
        assertNull(f.reads.dbViewNames("batch"), "views need a database")
        assertTrue(f.reads.isKnown("batch"))
    }

    @Test
    @DisplayName("a database read of an unknown id finds no database, and the id reads as unknown")
    fun unknownIdHasNoDatabase(@TempDir root: Path) {
        val f = Fixture(root)
        assertFalse(f.reads.isKnown("nope"))
        assertEquals(DbQueryResult.NoDatabase, f.reads.dbSummary("nope", "A"))
        assertEquals(DbQueryResult.NoDatabase, f.reads.dbCompare("nope", "Wait"))
    }

    @Test
    @DisplayName("an external database is opened by path and read under the id it is given")
    fun externalDatabase(@TempDir root: Path) {
        val f = Fixture(root)
        val dir = root.resolve("elsewhere")
        Files.createDirectories(dir)
        KSLDatabase("outside.db", dir).use { db ->
            for (name in listOf("one", "two")) {
                val m = Model("Outside", autoCSVReports = false)
                m.numberOfReplications = 3
                m.lengthOfReplication = 500.0
                m.experimentName = name
                GIGcQueue(m, name = "Q")
                KSLDatabaseObserver(m, db)
                m.simulate()
            }
        }
        val opened = assertIs<ExternalOpen.Opened>(f.reads.openExternal(dir.toString()))
        assertEquals(listOf("one", "two"), opened.experiments.map { it.name })
        assertTrue(opened.resultId.startsWith("external-"))
        assertTrue(f.reads.isKnown(opened.resultId))
        assertTrue(f.reads.dbStatus(opened.resultId).present)
        assertEquals(listOf("one", "two"), f.reads.dbExperiments(opened.resultId)!!.map { it.name })

        assertIs<ExternalOpen.NotOpened>(f.reads.openExternal(root.resolve("missing").toString()))
        val empty = root.resolve("empty").also { Files.createDirectories(it) }
        assertIs<ExternalOpen.NotOpened>(f.reads.openExternal(empty.toString()))
    }

    @Test
    @DisplayName("a comparison direction is read from its names, in any case")
    fun directionNames() {
        assertEquals(MCBDirection.BOTH, ResultReadService.directionOf(null))
        assertEquals(MCBDirection.MAX, ResultReadService.directionOf("larger_is_better"))
        assertEquals(MCBDirection.MIN, ResultReadService.directionOf("Min"))
        assertNull(ResultReadService.directionOf("sideways"))
    }
}

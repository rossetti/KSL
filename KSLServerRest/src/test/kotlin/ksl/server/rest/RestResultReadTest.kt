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

package ksl.server.rest

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ksl.app.config.ExperimentRunOverrides
import ksl.app.config.ModelReference
import ksl.app.config.OutputConfig
import ksl.app.config.RunConfiguration
import ksl.app.config.RunConfigurationJson
import ksl.app.config.ScenarioSpec
import ksl.service.capability.dbanalysis.DbQueryResult
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultKind
import ksl.service.store.ResultStore
import ksl.service.store.StoredResult
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The REST server reads stored results as the MCP server does: a database summary or comparison of a batch with no
 * database answers from the stored batch, the comparison report takes a direction, and a read that finds nothing
 * says whether the result is unknown, has no database, is not a batch, or has no such response or design point.
 */
class RestResultReadTest {

    private class Fixture(root: Path) : AutoCloseable {
        val registry = TestBundles.registry()
        val resultStore = ResultStore(root.resolve("results"))
        val service = KslRestService(registry, resultStore = resultStore, artifactStore = ArtifactStore(root.resolve("runs")))

        suspend fun runScenarios(enableDb: Boolean): String {
            val doc = RunConfigurationJson.encode(
                RunConfiguration(
                    scenarios = listOf("baseline", "alt").map {
                        ScenarioSpec(
                            name = it,
                            modelReference = ModelReference.ByProviderId("MM1"),
                            runOverrides = ExperimentRunOverrides(numberOfReplications = 4, lengthOfReplication = 2000.0),
                        )
                    },
                    outputConfig = OutputConfig(enableKSLDatabase = enableDb),
                ),
            )
            val submission = service.submitRunDocument(doc)
            withTimeout(90_000) { while (service.runResult(submission.jobId) == null) delay(100) }
            return submission.resultId
        }

        /** Stores a payload directly, for the reads that need no run. */
        fun seed(resultId: String, kind: ResultKind, payload: kotlinx.serialization.json.JsonObject) {
            resultStore.put(StoredResult(resultId, kind, Clock.System.now(), buildJsonObject {}, payload))
        }

        override fun close() {
            service.close()
            registry.close()
        }
    }

    private val run = buildJsonObject {
        put("type", "completed")
        put("responses", buildJsonArray { add(buildJsonObject { put("name", "System Time"); put("average", 1.5) }) })
    }

    private val batch = buildJsonObject {
        put("type", "batch")
        put("items", buildJsonArray { add(run) })
    }

    @Test
    @DisplayName("a summary and a comparison of a batch with no database answer from the stored batch")
    fun headlessBatchAnswersFromTheBatch(@TempDir root: Path) = runBlocking<Unit> {
        Fixture(root).use { f ->
            val id = f.runScenarios(enableDb = false)
            val summary = assertIs<DbQueryResult.Json>(f.service.dbSummary(id, "baseline"))
            assertTrue(Json.parseToJsonElement(summary.payload).jsonArray.isNotEmpty(), "summary rows expected")
            val compare = assertIs<DbQueryResult.Json>(f.service.dbCompare(id, "System Time", null, 0.0, 0.95))
            assertTrue(Json.parseToJsonElement(compare.payload).jsonObject["intervals"]!!.jsonArray.isNotEmpty())
        }
    }

    @Test
    @DisplayName("the comparison report takes a direction")
    fun compareReportTakesADirection(@TempDir root: Path) = testApplication {
        val f = Fixture(root)
        application { kslRestModule(f.service) }
        try {
            val id = f.runScenarios(enableDb = true)
            suspend fun report(direction: String?): List<String> {
                val body = buildJsonObject {
                    put("response", "System Time")
                    if (direction != null) put("direction", direction)
                }
                val response = client.post("/results/$id/database/compare/report") {
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                return (Json.parseToJsonElement(response.bodyAsText()) as JsonArray)
                    .map { it.jsonObject["name"]!!.jsonPrimitive.content }
                    .filter { it.startsWith("comparison-mca") && it.endsWith(".html") }
            }
            val both = report(null)
            val smaller = report("MIN") - both.toSet()
            assertTrue(smaller.isNotEmpty(), "a report for the smaller-is-better direction is a different report")
            val bad = client.post("/results/$id/database/compare/report") {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("response", "System Time"); put("direction", "SIDEWAYS") }.toString())
            }
            assertEquals(HttpStatusCode.BadRequest, bad.status)
            val plain = client.post("/results/$id/database/compare") {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("response", "System Time"); put("direction", "MIN") }.toString())
            }
            assertEquals(HttpStatusCode.BadRequest, plain.status, "the analysis route takes no direction")
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("a database read of an unknown id says the id is unknown, not that the database is missing")
    fun unknownIdIsNamed(@TempDir root: Path) = testApplication {
        val f = Fixture(root)
        application { kslRestModule(f.service) }
        try {
            f.seed("known", ResultKind.RUN, run)
            val unknown = client.get("/results/nope/database/experiments")
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            assertTrue(unknown.bodyAsText().contains("No result 'nope' is known"), unknown.bodyAsText())
            assertTrue("list_results" !in unknown.bodyAsText(), "REST guidance names no MCP tool")
            val noDb = client.get("/results/known/database/experiments")
            assertEquals(HttpStatusCode.NotFound, noDb.status)
            assertTrue(noDb.bodyAsText().contains("enableKSLDatabase"), noDb.bodyAsText())
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("a design-point or response read says which part was not found")
    fun missingPartsAreNamed(@TempDir root: Path) = testApplication {
        val f = Fixture(root)
        application { kslRestModule(f.service) }
        try {
            f.seed("single", ResultKind.RUN, run)
            f.seed("batch", ResultKind.BATCH, batch)
            suspend fun notFound(path: String): String {
                val response = client.get(path)
                assertEquals(HttpStatusCode.NotFound, response.status, path)
                return response.bodyAsText()
            }
            assertTrue(notFound("/results/single/design-points/0").contains("not a batch"))
            assertTrue(notFound("/results/batch/design-points/3").contains("out of range"))
            assertTrue(notFound("/results/nope/design-points/0").contains("no retained result 'nope'"))
            assertTrue(notFound("/results/single/responses/Throughput").contains("no response 'Throughput'"))
            assertTrue(notFound("/results/nope/responses/Throughput").contains("no retained result 'nope'"))
            assertNotEquals(HttpStatusCode.NotFound, client.get("/results/batch/design-points/0").status)
        } finally {
            f.close()
        }
    }
}

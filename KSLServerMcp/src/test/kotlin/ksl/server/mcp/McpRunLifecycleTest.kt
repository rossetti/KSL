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

package ksl.server.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ksl.service.capability.dbanalysis.ResultDatabaseService
import ksl.service.capability.run.BundleRegistry
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultStore
import org.junit.jupiter.api.DisplayName
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every MCP run path goes through the one run lifecycle: the asynchronous `submit_run` captures what the
 * blocking tools capture, identical requests in flight share one run, a rerun starts from clean folders, a
 * stored result is served only with the captures it was asked for, and a result is stored when its job ends.
 */
class McpRunLifecycleTest {

    private lateinit var registry: BundleRegistry
    private lateinit var resultStore: ResultStore
    private lateinit var artifactStore: ArtifactStore
    private lateinit var tools: KslMcpTools

    @BeforeTest
    fun setUp() {
        registry = TestBundles.registry()
        val root = Files.createTempDirectory("mcp-run-lifecycle")
        resultStore = ResultStore(root.resolve("results"))
        artifactStore = ArtifactStore(root.resolve("runs"))
        tools = KslMcpTools(registry, resultStore, artifactStore)
    }

    @AfterTest
    fun tearDown() {
        tools.close()
        registry.close()
    }

    private fun structured(r: CallToolResult): JsonObject =
        assertNotNull(r.structuredContent, "expected a structured result: ${r.content}").jsonObject

    private fun artifactNames(sc: JsonObject): List<String> =
        (sc["artifacts"] as? JsonArray)?.map { it.jsonObject["name"]!!.jsonPrimitive.content } ?: emptyList()

    private fun mm1(vararg extra: Pair<String, Boolean>) = buildJsonObject {
        put("bundleId", "ksl.examples.mm1"); put("modelId", "MM1")
        put("numberOfReplications", 2); put("lengthOfReplication", 300.0)
        extra.forEach { (k, v) -> put(k, v) }
    }

    /** Polls `get_run_events` until the job reads TERMINAL, without fetching its result. */
    private suspend fun awaitTerminal(jobId: String) = withTimeout(120_000) {
        while (structured(tools.getRunEvents(buildJsonObject { put("jobId", jobId) }))["status"]!!.jsonPrimitive.content != "TERMINAL") {
            delay(50)
        }
    }

    private suspend fun awaitResult(jobId: String): JsonObject = withTimeout(120_000) {
        var sc = structured(tools.getRunResult(buildJsonObject { put("jobId", jobId) }))
        while (sc["status"]?.jsonPrimitive?.content == "RUNNING" || sc["status"]?.jsonPrimitive?.content == "PENDING") {
            delay(50)
            sc = structured(tools.getRunResult(buildJsonObject { put("jobId", jobId) }))
        }
        sc
    }

    @Test
    @DisplayName("submit_run keeps the trace and the database it was asked for, as run_model does")
    fun submitRunKeepsItsCaptures() = runBlocking<Unit> {
        val submitted = structured(tools.submitRun(mm1("tracing" to true, "enableKSLDatabase" to true)))
        val jobId = submitted["jobId"]!!.jsonPrimitive.content
        val resultId = submitted["resultId"]!!.jsonPrimitive.content
        val sc = awaitResult(jobId)
        assertTrue(artifactNames(sc).any { it.endsWith(".atf") }, "expected the trace as an artifact; got ${artifactNames(sc)}")
        assertNotNull(ResultDatabaseService().locate(artifactStore.outputDirFor(resultId)), "expected the run's database")
    }

    @Test
    @DisplayName("a second identical submit_run while the first is running joins it")
    fun identicalSubmitJoinsTheRunningJob() = runBlocking<Unit> {
        val args = buildJsonObject {
            put("bundleId", "ksl.examples.mm1"); put("modelId", "MM1")
            put("numberOfReplications", 20); put("lengthOfReplication", 20_000.0)
        }
        val first = structured(tools.submitRun(args))
        val second = structured(tools.submitRun(args))
        assertEquals(first["jobId"], second["jobId"], "the second request should get the running job")
        assertEquals(true, second["joined"]?.jsonPrimitive?.booleanOrNull, "and say that it joined it")
        awaitResult(first["jobId"]!!.jsonPrimitive.content)
    }

    @Test
    @DisplayName("a rerun after a stored failure lists none of the failed attempt's files")
    fun rerunStartsFromCleanFolders() = runBlocking<Unit> {
        val first = structured(tools.runModel(mm1("tracing" to true)))
        val resultId = first["resultId"]!!.jsonPrimitive.content
        // The failed attempt: its result stored as a failure, and a file of its own left in the folder.
        val stored = assertNotNull(resultStore.get(resultId))
        resultStore.put(stored.copy(payload = Json.encodeToJsonElement(RunResultDto.serializer(), RunResultDto.Failed("E", "boom"))))
        Files.writeString(artifactStore.dirFor(resultId).resolve("left-by-the-failure.txt"), "stale")

        val rerun = structured(tools.runModel(mm1("tracing" to true)))
        assertEquals(false, rerun["cached"]?.jsonPrimitive?.booleanOrNull, "a stored failure is not served")
        assertFalse("left-by-the-failure.txt" in artifactNames(rerun), "the failed attempt's file is listed: ${artifactNames(rerun)}")
    }

    @Test
    @DisplayName("a stored run that asked for a database is not served when its database is gone")
    fun resultWithoutItsDatabaseRunsAgain() = runBlocking<Unit> {
        val first = structured(tools.runModel(mm1("enableKSLDatabase" to true)))
        val resultId = first["resultId"]!!.jsonPrimitive.content
        val db = assertNotNull(ResultDatabaseService().locate(artifactStore.outputDirFor(resultId)))
        Files.delete(db)

        val again = structured(tools.runModel(mm1("enableKSLDatabase" to true)))
        assertEquals(false, again["cached"]?.jsonPrimitive?.booleanOrNull, "a result without its database must run again")
        assertNotNull(ResultDatabaseService().locate(artifactStore.outputDirFor(resultId)), "the rerun keeps a database")
    }

    @Test
    @DisplayName("a run that keeps a database runs whole rather than topping up a shorter one")
    fun capturingRunDoesNotTopUp() = runBlocking<Unit> {
        fun reps(n: Int) = buildJsonObject {
            put("bundleId", "ksl.examples.mm1"); put("modelId", "MM1")
            put("numberOfReplications", n); put("lengthOfReplication", 300.0)
            put("enableKSLDatabase", true)
        }
        structured(tools.runModel(reps(2)))
        val longer = structured(tools.runModel(reps(4)))
        assertEquals(null, longer["reusedReplications"], "its database would hold only the added replications")
    }

    @Test
    @DisplayName("a submitted run is stored when its job ends, before anyone fetches it")
    fun resultIsStoredWhenTheJobEnds() = runBlocking<Unit> {
        val submitted = structured(tools.submitRun(mm1()))
        awaitTerminal(submitted["jobId"]!!.jsonPrimitive.content)
        assertNotNull(resultStore.get(submitted["resultId"]!!.jsonPrimitive.content), "stored without a fetch")
    }
}

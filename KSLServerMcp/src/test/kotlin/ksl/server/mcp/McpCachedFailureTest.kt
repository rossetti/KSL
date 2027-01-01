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

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ksl.service.capability.run.BundleRegistry
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.store.ResultStore
import org.junit.jupiter.api.DisplayName
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A stored failed or cancelled run is kept for diagnosis but never served as a cache hit: the identical
 * request runs again. This covers the blocking tools that cache through the result store directly
 * (designed experiments here; optimization documents share the same path).
 */
class McpCachedFailureTest {

    private lateinit var registry: BundleRegistry
    private lateinit var resultStore: ResultStore
    private lateinit var tools: KslMcpTools

    @BeforeTest
    fun setUp() {
        registry = TestBundles.registry()
        resultStore = ResultStore(Files.createTempDirectory("mcp-cached-failure"))
        val settings = ksl.app.settings.UserSettingsStore(
            settingsDir = Files.createTempDirectory("mcp-ksl"),
            userHome = Files.createTempDirectory("mcp-home"),
            defaultWorkspaceProvider = { Files.createTempDirectory("mcp-ws") },
        )
        tools = KslMcpTools(registry, resultStore, workspace = ksl.service.config.WorkspaceService(settings = settings))
    }

    @AfterTest
    fun tearDown() {
        tools.close()
        registry.close()
    }

    private fun experimentArguments(): JsonObject {
        val (bundleId, modelId, descriptor) = assertNotNull(
            registry.listBundles().firstNotNullOfOrNull { bundle ->
                bundle.modelIds.firstNotNullOfOrNull { modelId ->
                    val descriptor = runCatching { registry.describeModel(bundle.bundleId, modelId) }.getOrNull()
                    if (descriptor != null && descriptor.controls.numericControls.size >= 2) {
                        Triple(bundle.bundleId, modelId, descriptor)
                    } else {
                        null
                    }
                }
            },
            "expected a test model with at least two numeric controls",
        )
        return buildJsonObject {
            put("bundleId", bundleId)
            put("modelId", modelId)
            put(
                "factors",
                buildJsonArray {
                    descriptor.controls.numericControls.take(2).forEach { control ->
                        add(
                            buildJsonObject {
                                put("name", control.keyName)
                                put("controlKey", control.keyName)
                                put("low", control.value)
                                put("high", control.value + 1.0)
                            },
                        )
                    }
                },
            )
            put("numRepsPerDesignPoint", 2)
        }
    }

    private fun replaceWithFailure(resultId: String) {
        val stored = assertNotNull(resultStore.get(resultId), "the first run should be stored")
        resultStore.put(
            stored.copy(payload = Json.encodeToJsonElement(RunResultDto.serializer(), RunResultDto.Failed("E", "boom"))),
        )
    }

    @Test
    @DisplayName("an identical experiment runs again when the stored result is a failure")
    fun storedFailedExperimentRunsAgain() = runBlocking {
        val arguments = experimentArguments()
        val first = tools.runExperiment(arguments).structuredContent!!.jsonObject
        assertEquals("batch", first["type"]!!.jsonPrimitive.content, "the fixture experiment should run: $first")
        val resultId = first["resultId"]!!.jsonPrimitive.content
        replaceWithFailure(resultId)

        val second = tools.runExperiment(arguments).structuredContent!!.jsonObject
        assertEquals("batch", second["type"]!!.jsonPrimitive.content, "the failure must not be served: $second")
        assertEquals(false, second["cached"]!!.jsonPrimitive.content.toBoolean(), "the rerun is not a cache hit")

        val third = tools.runExperiment(arguments).structuredContent!!.jsonObject
        assertEquals(true, third["cached"]!!.jsonPrimitive.content.toBoolean(), "the rerun's success is then served")
    }
}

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

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import ksl.app.config.ExperimentRunOverrides
import ksl.app.config.ModelReference
import ksl.app.config.OutputConfig
import ksl.app.config.RunConfiguration
import ksl.app.config.RunConfigurationJson
import ksl.app.config.ScenarioSpec
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.capability.run.holdsServableResult
import ksl.service.store.ArtifactStore
import ksl.service.store.ResultStore
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A stored failed or cancelled run is kept for diagnosis but never served as a cache hit: the identical
 * request runs again, and the rerun's success replaces the failure.
 */
class RestCachedFailureTest {

    private val document: String = RunConfigurationJson.encode(
        RunConfiguration(
            scenarios = listOf(
                ScenarioSpec(
                    name = "baseline",
                    modelReference = ModelReference.ByProviderId("MM1"),
                    runOverrides = ExperimentRunOverrides(numberOfReplications = 2, lengthOfReplication = 500.0),
                ),
            ),
            outputConfig = OutputConfig(reports = emptySet()),
        ),
    )

    @Test
    @DisplayName("an identical run reruns when the stored result is a failure, and its success replaces it")
    fun storedFailedRunRunsAgain() = runBlocking {
        val root = Files.createTempDirectory("rest-cached-failure")
        val registry = TestBundles.registry()
        val resultStore = ResultStore(root)
        val service = KslRestService(registry, resultStore = resultStore, artifactStore = ArtifactStore(root))
        try {
            val first = service.submitRunDocument(document)
            withTimeout(90_000) { while (service.runResult(first.jobId) == null) delay(100) }
            val stored = assertNotNull(resultStore.get(first.resultId), "the first run should be stored")
            resultStore.put(
                stored.copy(payload = Json.encodeToJsonElement(RunResultDto.serializer(), RunResultDto.Failed("E", "boom"))),
            )

            val second = service.submitRunDocument(document)
            assertFalse(second.cached, "a stored failure must not be served as a cache hit")
            val rerun = withTimeout(90_000) {
                var result: RunResultDto? = null
                while (result == null) { result = service.runResult(second.jobId); if (result == null) delay(100) }
                result
            }
            assertIs<RunResultDto.Completed>(rerun)
            assertTrue(resultStore.get(first.resultId)!!.holdsServableResult(), "the rerun's success replaces the failure")

            val third = service.submitRunDocument(document)
            assertEquals(true, third.cached, "the replaced success is then served")
        } finally {
            service.close()
            registry.close()
        }
    }
}

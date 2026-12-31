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

package ksl.service.capability.run

import kotlin.time.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ksl.service.capability.run.dto.BatchItemDto
import ksl.service.capability.run.dto.OrchestratorSummaryDto
import ksl.service.capability.run.dto.RunResultDto
import ksl.service.capability.run.dto.RunSummaryDto
import ksl.service.capability.run.dto.SolutionDto
import ksl.service.store.ResultKind
import ksl.service.store.StoredResult
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Retain and mark, never serve: a run whose result is `Failed` or `Cancelled` is kept in the store for diagnosis
 * but is never served as a cache hit, so the identical request runs again. Successful results are servable.
 */
class ResultServabilityTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun stored(dto: RunResultDto) = StoredResult(
        resultId = "x", kind = ResultKind.RUN, createdAt = Clock.System.now(),
        request = JsonNull, payload = json.encodeToJsonElement(RunResultDto.serializer(), dto),
    )

    @Test
    @DisplayName("holdsServableResult marks only failures non-servable")
    fun onlyFailuresAreNotServable() {
        val now = Clock.System.now()
        val runSummary = RunSummaryDto("r", "M", "exp", 1, 1, "COMPLETED_ALL_STEPS", now, now)
        val orchSummary = OrchestratorSummaryDto("r", "orch", 1, 1, 0, now, now)

        assertTrue(stored(RunResultDto.Completed(runSummary, emptyList())).holdsServableResult())
        assertTrue(stored(RunResultDto.BatchCompleted(orchSummary, listOf(BatchItemDto("i", emptyList())))).holdsServableResult())
        assertTrue(
            stored(RunResultDto.OptimizationCompleted(orchSummary, SolutionDto(emptyMap(), 0.0, 0.0, isValid = true), emptyList()))
                .holdsServableResult(),
        )
        assertFalse(stored(RunResultDto.Failed("E", "boom")).holdsServableResult())
        assertFalse(stored(RunResultDto.Cancelled("user")).holdsServableResult())

        // A non-run payload (no run `type` discriminator, e.g. a fit report) is servable.
        val fitLike = StoredResult("f", ResultKind.FIT, now, JsonNull, buildJsonObject { put("datasetName", "svc") })
        assertTrue(fitLike.holdsServableResult(), "a non-run payload has no failure type and is servable")
    }
}

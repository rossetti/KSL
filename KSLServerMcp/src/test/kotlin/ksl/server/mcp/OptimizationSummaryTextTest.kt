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

import kotlin.time.Clock
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ksl.service.store.ResultKind
import ksl.service.store.StoredResult
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The text an optimization result is reported with, led by its recommended solution. */
class OptimizationSummaryTextTest {

    private fun JsonObjectBuilder.solution(key: String, x: Double, obj: Double) = putJsonObject(key) {
        putJsonObject("inputs") { put("x", x) }
        put("estimatedObjFncValue", obj)
        put("penalizedObjFncValue", obj)
        put("isValid", true)
    }

    private fun stored(body: JsonObjectBuilder.() -> Unit) = StoredResult(
        resultId = "r1", kind = ResultKind.OPTIMIZATION, createdAt = Clock.System.now(),
        request = buildJsonObject { },
        payload = buildJsonObject {
            put("type", "optimization")
            putJsonArray("iterations") { }
            body()
        }
    )

    @Test
    @DisplayName("A recommended solution other than the best observed leads, with its interval, and both are given")
    fun aDifferentRecommendationLeadsAndBothAreGiven() {
        val text = runSummary(stored {
            put("algorithm", "ISC")
            solution("best", 3.0, 1.0)
            solution("recommended", 4.0, 1.2)
            putJsonObject("recommendedInterval") { put("lower", 1.1); put("upper", 1.3) }
        }, fromCache = false)
        val lead = text.indexOf("Recommended solution:")
        assertTrue(lead >= 0, text)
        assertTrue(text.indexOf("Best observed:") > lead, text)
        assertTrue(text.contains("[1.1, 1.3]"), text)
        assertTrue(text.contains("Algorithm: ISC"), text)
    }

    @Test
    @DisplayName("A recommendation equal to the best observed is given once")
    fun anEqualRecommendationIsGivenOnce() {
        val text = runSummary(stored {
            solution("best", 3.0, 1.0)
            solution("recommended", 3.0, 1.0)
        }, fromCache = false)
        assertTrue(text.contains("Recommended solution:"), text)
        assertFalse(text.contains("Best observed:"), text)
    }

    @Test
    @DisplayName("A recommendation at the best observed point is given once, with its interval")
    fun aRecommendationAtTheBestPointIsGivenOnceWithItsInterval() {
        val text = runSummary(stored {
            solution("best", 3.0, 1.0)
            solution("recommended", 3.0, 1.1)
            putJsonObject("recommendedInterval") { put("lower", 1.0); put("upper", 1.2) }
        }, fromCache = false)
        assertTrue(text.contains("[1.0, 1.2]"), text)
        assertFalse(text.contains("Best observed:"), text)
    }

    @Test
    @DisplayName("A result stored before the recommended solution was kept is reported from its best")
    fun anOlderRecordIsReportedFromItsBest() {
        val text = runSummary(stored { solution("best", 3.0, 1.0) }, fromCache = true)
        assertTrue(text.contains("Recommended solution: {\"inputs\":{\"x\":3.0}"), text)
        assertFalse(text.contains("Best observed:"), text)
    }
}

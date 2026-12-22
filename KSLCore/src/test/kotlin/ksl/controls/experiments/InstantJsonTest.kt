package ksl.controls.experiments

import ksl.simopt.evaluator.ModelInputs
import ksl.simulation.Model
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.time.Instant

/**
 *  Instants are written to JSON as the same strings R1.9 wrote, and those strings read back as the same instants.
 *  The expected strings were produced by the kotlinx-datetime 0.6 Instant that R1.9 serialized, whose serializer
 *  writes the instant's string form.
 */
class InstantJsonTest {

    /** Each instant with the string R1.9 wrote for it. */
    private val fixture: List<Pair<Instant, String>> = listOf(
        Instant.DISTANT_PAST to "-100001-12-31T23:59:59.999999999Z",
        Instant.DISTANT_FUTURE to "+100000-01-01T00:00:00Z",
        Instant.fromEpochSeconds(1760463296L, 0L) to "2025-10-14T17:34:56Z",
        Instant.fromEpochMilliseconds(1760463296789L) to "2025-10-14T17:34:56.789Z",
        Instant.fromEpochSeconds(1760463296L, 123456789L) to "2025-10-14T17:34:56.123456789Z",
    )

    @Test
    @DisplayName("A model-inputs request time is written as R1.9 wrote it and reads back")
    fun modelInputsRequestTime() {
        for ((instant, expected) in fixture) {
            val inputs = ModelInputs("model", 2, requestTime = instant)
            val json = Json.encodeToString(ModelInputs.serializer(), inputs)
            assertEquals(expected, Json.parseToJsonElement(json).jsonObject["requestTime"]!!.jsonPrimitive.content)
            assertEquals(inputs, Json.decodeFromString(ModelInputs.serializer(), json))
        }
    }

    @Test
    @DisplayName("A simulation run's execution times are written as R1.9 wrote them and read back")
    fun simulationRunExecutionTimes() {
        val model = Model("InstantJson")
        // a finite length, so that the plain Json used below can read the run back
        model.lengthOfReplication = 100.0
        val parameters = model.extractRunParameters()
        // a run that has not executed holds its defaults, which are not written
        val notRunJson = Json.parseToJsonElement(SimulationRun("model", parameters).toJson()).jsonObject
        assertNull(notRunJson["beginExecutionTime"])
        assertNull(notRunJson["endExecutionTime"])
        for ((instant, expected) in fixture) {
            val run = SimulationRun("model", parameters)
            run.beginExecutionTime = instant
            run.endExecutionTime = instant
            val json = run.toJson()
            val obj = Json.parseToJsonElement(json).jsonObject
            // each time is written unless it is its default (the extreme past for the beginning, the
            // extreme future for the end)
            if (instant != Instant.DISTANT_PAST) {
                assertEquals(expected, obj["beginExecutionTime"]!!.jsonPrimitive.content)
            }
            if (instant != Instant.DISTANT_FUTURE) {
                assertEquals(expected, obj["endExecutionTime"]!!.jsonPrimitive.content)
            }
            val back = Json.decodeFromString(SimulationRun.serializer(), json)
            assertEquals(instant, back.beginExecutionTime)
            assertEquals(instant, back.endExecutionTime)
        }
    }
}

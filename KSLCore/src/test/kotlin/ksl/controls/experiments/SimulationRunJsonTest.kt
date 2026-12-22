package ksl.controls.experiments

import ksl.simopt.cache.MemorySimulationRunCache
import ksl.simopt.cache.SimulationRunEvictionRuleIfc
import ksl.simopt.evaluator.ModelInputs
import ksl.simulation.Model
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  A simulation run, and a cache of them, write to JSON whatever numbers they hold, and read back the same. A new
 *  model's replication length is infinite, and a response with no observations has a NaN average.
 */
class SimulationRunJsonTest {

    private val reader = Json {
        allowSpecialFloatingPointValues = true
        allowStructuredMapKeys = true
    }

    private fun run(length: Double, results: DoubleArray): SimulationRun {
        val model = Model("SimulationRunJson")
        model.lengthOfReplication = length
        val run = SimulationRun("model", model.extractRunParameters(), inputs = mapOf("x" to 2.0))
        run.results = mapOf("Response" to results)
        return run
    }

    @Test
    @DisplayName("A run with an infinite replication length is written and reads back")
    fun infiniteLength() {
        val back = reader.decodeFromString<SimulationRun>(run(Double.POSITIVE_INFINITY, doubleArrayOf(1.0)).toJson())
        assertEquals(Double.POSITIVE_INFINITY, back.experimentRunParameters.lengthOfReplication)
    }

    @Test
    @DisplayName("A run whose results hold NaN and infinite values is written and reads back")
    fun specialResults() {
        val results = doubleArrayOf(1.5, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        val back = reader.decodeFromString<SimulationRun>(run(100.0, results).toJson())
        assertArrayEquals(results, back.results["Response"])
    }

    private fun assertCacheRoundTrips(run: SimulationRun, evictionRule: SimulationRunEvictionRuleIfc? = null) {
        val key = ModelInputs("model", 1, mapOf("x" to 2.0), setOf("Response"))
        val cache = MemorySimulationRunCache()
        cache.evictionRule = evictionRule
        cache[key] = run
        val back = reader.decodeFromString<MemorySimulationRunCache>(cache.toJson())
        assertEquals(cache.capacity, back.capacity)
        assertEquals(setOf(key), back.keys)
        assertEquals(
            run.experimentRunParameters.lengthOfReplication,
            back[key]!!.experimentRunParameters.lengthOfReplication
        )
        assertArrayEquals(run.results["Response"], back[key]!!.results["Response"])
    }

    @Test
    @DisplayName("A cache holding a run with finite values is written and reads back")
    fun cacheWithFiniteRun() = assertCacheRoundTrips(run(100.0, doubleArrayOf(1.5)))

    @Test
    @DisplayName("A cache holding a run with infinite and NaN values is written and reads back")
    fun cacheWithSpecialValues() =
        assertCacheRoundTrips(run(Double.POSITIVE_INFINITY, doubleArrayOf(1.5, Double.NaN)))

    @Test
    @DisplayName("A cache with an eviction rule is written without the rule")
    fun cacheWithEvictionRule() =
        assertCacheRoundTrips(run(100.0, doubleArrayOf(1.5))) { cache -> cache.keys.first() }
}

package ksl.utilities.moda

import ksl.utilities.Interval
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ModaWeightRuleTest {

    private val bad = listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0)

    private fun twoMetrics(): Pair<MetricIfc, MetricIfc> = Metric("Cost", Interval(0.0, 100.0)) to Metric("Delay", Interval(0.0, 100.0))

    @Test
    @DisplayName("The weight checks judge one weight and a set of weights")
    fun theChecksJudgeWeights() {
        for (w in bad) {
            assertNotNull(AdditiveMODAModel.weightProblem(w), "weight $w")
            assertFalse(AdditiveMODAModel.areValidWeights(listOf(1.0, w)), "weights with $w")
        }
        assertNull(AdditiveMODAModel.weightProblem(0.0))
        assertNotNull(AdditiveMODAModel.weightsProblem(listOf(0.0, 0.0)), "a zero total")
        assertTrue(AdditiveMODAModel.areValidWeights(listOf(0.0, 2.0)))
    }

    @Test
    @DisplayName("Assigning or normalizing NaN, infinite or negative weights is refused")
    fun badWeightsAreRefused() {
        val (cost, delay) = twoMetrics()
        val definitions: Map<MetricIfc, ValueFunctionIfc> = mapOf(cost to LinearValueFunction(), delay to LinearValueFunction())
        for (w in bad) {
            assertThrows<IllegalArgumentException>("assign $w") { AdditiveMODAModel(definitions, mapOf(cost to 1.0, delay to w)) }
            assertThrows<IllegalArgumentException>("normalize $w") { AdditiveMODAModel.normalizeWeights(doubleArrayOf(1.0, w)) }
        }
    }

    @Test
    @DisplayName("Weights whose total would overflow are normalized to halves")
    fun overflowingWeightsAreNormalized() {
        val (cost, delay) = twoMetrics()
        val model = AdditiveMODAModel(
            mapOf(cost to LinearValueFunction(), delay to LinearValueFunction()),
            mapOf(cost to 1e308, delay to 1e308)
        )
        assertEquals(0.5, model.weights[cost]!!, 1e-15)
        assertEquals(0.5, model.weights[delay]!!, 1e-15)
        val array = doubleArrayOf(1e308, 1e308)
        AdditiveMODAModel.normalizeWeights(array)
        assertEquals(listOf(0.5, 0.5), array.toList())
    }

    @Test
    @DisplayName("Elicited ratings follow the weight rule, with a check")
    fun elicitedRatingsFollowTheRule() {
        for (w in bad) {
            val record = ElicitationRecord(listOf("A", "B"), mapOf("A" to 100.0, "B" to w), emptyMap(), emptyList())
            assertNotNull(record.ratingsProblem(), "rating $w")
            assertThrows<IllegalStateException>("rating $w") { record.weights() }
        }
        val good = ElicitationRecord(listOf("A", "B"), mapOf("A" to 100.0, "B" to 0.0), emptyMap(), emptyList())
        assertNull(good.ratingsProblem())
        assertEquals(1.0, good.weights()["A"]!!, 0.0)
    }

    @Test
    @DisplayName("The analyzer's weights follow the rule, and a zero weight is accepted")
    fun analyzerWeightsFollowTheRule() {
        for (w in bad) {
            assertThrows<IllegalArgumentException>("definition $w") { MODAAnalyzerData("Cost", weight = w) }
        }
        assertEquals(0.0, MODAAnalyzerData("Cost", weight = 0.0).weight)
        val data = listOf("A", "B").flatMap { alternative ->
            (1..2).map { rep ->
                ksl.utilities.io.dbutil.WithinRepViewData(
                    exp_name = alternative, run_name = alternative, num_reps = 2, start_rep_id = 1, last_rep_id = 2,
                    stat_name = "Cost", rep_id = rep, rep_value = rep + if (alternative == "A") 1.0 else 3.0
                )
            }
        }
        val analyzer = MODAAnalyzer(setOf("A", "B"), setOf(MODAAnalyzerData("Cost")), data)
        for (w in bad) {
            assertThrows<IllegalArgumentException>("change to $w") { analyzer.changeWeights(mapOf("Cost" to w)) }
        }
        analyzer.changeWeights(mapOf("Cost" to 2.0))
    }

    @Test
    @DisplayName("Redefining an additive model's metrics gives them weights, so its overall values can be computed")
    fun redefiningMetricsGivesWeights() {
        val (cost, delay) = twoMetrics()
        val model = AdditiveMODAModel(mapOf(cost to LinearValueFunction()))
        model.defineMetrics(mapOf(cost to LinearValueFunction(), delay to LinearValueFunction()))
        assertEquals(mapOf(cost to 0.5, delay to 0.5), model.weights)
        model.defineAlternatives(mapOf("A" to listOf(Score(cost, 20.0), Score(delay, 40.0)), "B" to listOf(Score(cost, 30.0), Score(delay, 10.0))))
        assertTrue(model.multiObjectiveValuesByAlternative().values.all { it.isFinite() })

        model.defineMetrics(mapOf(cost to LinearValueFunction(), delay to LinearValueFunction()), mapOf(cost to 3.0, delay to 1.0))
        assertEquals(0.75, model.weights[cost]!!, 1e-15)
        model.defineMetrics(emptyMap())
        assertTrue(model.weights.isEmpty())
    }

    @Test
    @DisplayName("Normalizing keeps a zero last weight at zero rather than a rounding step below it")
    fun normalizingKeepsAZeroLastWeightAtZero() {
        val weights = doubleArrayOf(0.24272193813476206, 0.8180771182167167, 0.0)
        AdditiveMODAModel.normalizeWeights(weights)
        assertTrue(weights.all { it >= 0.0 }, weights.contentToString())
        assertTrue(AdditiveMODAModel.areValidWeights(weights.toList()))
    }

    @Test
    @DisplayName("Redefining metrics with refused weights leaves the model as it was")
    fun redefiningMetricsWithRefusedWeightsChangesNothing() {
        val (cost, delay) = twoMetrics()
        val model = AdditiveMODAModel(mapOf(cost to LinearValueFunction(), delay to LinearValueFunction()))
        model.defineAlternatives(mapOf(
            "A" to listOf(Score(cost, 10.0), Score(delay, 20.0)),
            "B" to listOf(Score(cost, 30.0), Score(delay, 5.0))
        ))
        val other = Metric("Other", Interval(0.0, 100.0))
        assertThrows<IllegalArgumentException> {
            model.defineMetrics(mapOf(other to LinearValueFunction()), mapOf(other to -1.0))
        }
        assertEquals(listOf("Cost", "Delay"), model.metrics.map { it.name })
        assertEquals(listOf("A", "B"), model.alternatives)
    }

    @Test
    @DisplayName("The analyzer refuses changed weights with no positive total")
    fun analyzerRefusesWeightsWithNoPositiveTotal() {
        val data = listOf("A", "B").flatMap { alternative ->
            (1..2).map { rep ->
                ksl.utilities.io.dbutil.WithinRepViewData(
                    exp_name = alternative, run_name = alternative, num_reps = 2, start_rep_id = 1, last_rep_id = 2,
                    stat_name = "Cost", rep_id = rep, rep_value = rep + if (alternative == "A") 1.0 else 3.0
                )
            }
        }
        val analyzer = MODAAnalyzer(setOf("A", "B"), setOf(MODAAnalyzerData("Cost")), data)
        assertThrows<IllegalArgumentException> { analyzer.changeWeights(mapOf("Cost" to 0.0)) }
        // a weight set through the deprecated setter is checked when an analyzer reads it
        val definition = MODAAnalyzerData("Cost")
        @Suppress("DEPRECATION")
        definition.weight = Double.NaN
        assertThrows<IllegalArgumentException> { MODAAnalyzer(setOf("A", "B"), setOf(definition), data) }
        assertThrows<IllegalArgumentException> {
            MODAAnalyzer(setOf("A", "B"), setOf(MODAAnalyzerData("Cost", weight = 0.0)), data)
        }
    }

    @Test
    @DisplayName("A model given its own weights keeps them, alone or with its metrics redefined")
    fun aModelKeepsItsOwnWeights() {
        val (cost, delay) = twoMetrics()
        val definitions: Map<MetricIfc, ValueFunctionIfc> = mapOf(cost to LinearValueFunction(), delay to LinearValueFunction())
        val model = AdditiveMODAModel(definitions, mapOf(cost to 3.0, delay to 1.0))
        val expected = mapOf(cost to 0.75, delay to 0.25)
        model.assignWeights(model.weights)
        assertEquals(expected, model.weights)
        model.defineMetrics(definitions, model.weights)
        assertEquals(expected, model.weights)
    }
}

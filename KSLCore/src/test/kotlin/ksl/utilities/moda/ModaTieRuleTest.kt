package ksl.utilities.moda

import ksl.utilities.Interval
import ksl.utilities.io.dbutil.WithinRepViewData
import ksl.utilities.statistic.Statistic.Companion.Ranking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class ModaTieRuleTest {

    private val domain = Interval(0.0, 2000.0)

    /**
     *  A model of the metrics in [scores] (metric name to each alternative's score, in [alternatives] order), each
     *  with a fixed domain, smaller better, a linear value function unless [functions] names one, and equal weights.
     */
    private fun model(
        alternatives: List<String>,
        scores: Map<String, List<Double>>,
        functions: Map<String, ValueFunctionIfc> = emptyMap(),
        method: Ranking = Ranking.Competition
    ): AdditiveMODAModel {
        val metrics = scores.keys.associateWith { Metric(it, domain, false, false) }
        val definitions: Map<MetricIfc, ValueFunctionIfc> =
            metrics.entries.associate { (name, metric) -> metric as MetricIfc to (functions[name] ?: LinearValueFunction()) }
        val model = AdditiveMODAModel(definitions)
        model.defaultRankingMethod = method
        model.defineAlternatives(
            alternatives.withIndex().associate { (i, alternative) ->
                alternative to scores.map { (name, list) -> Score(metrics[name]!!, list[i]) }
            },
            allowRescalingByMetrics = false
        )
        return model
    }

    private fun ranksOf(model: AdditiveMODAModel, metric: String, method: Ranking = model.defaultRankingMethod) =
        model.metricRanks(model.metrics.first { it.name == metric }, method)

    @Test
    @DisplayName("A tie group is anchored on its best member, not chained")
    fun tieGroupsAreAnchored() {
        val t = MODAModel.tiedScoreRelativeTolerance * 1000.0
        val m = model(listOf("A", "B", "C"), mapOf("X" to listOf(1000.0, 1000.0 + 0.8 * t, 1000.0 + 1.6 * t)))
        assertEquals(listOf(1.0, 1.0, 3.0), ranksOf(m, "X"))
    }

    @Test
    @DisplayName("Scores differing by rounding noise tie for the domain rule and for ranks alike")
    fun roundingNoiseTiesEverywhere() {
        val metric = Metric("X", Interval(0.0, 100.0))
        val fitted = AdditiveMODAModel(mapOf(metric to LinearValueFunction()))
        fitted.defineAlternatives(mapOf("A" to listOf(Score(metric, 7.0)), "B" to listOf(Score(metric, 7.0 + 5e-12))))
        assertTrue(fitted.warnings.any { it is ModaWarning.TiedScores }, "the domain rule judged them tied")
        val m = model(listOf("A", "B"), mapOf("X" to listOf(7.0, 7.0 + 5e-12)))
        assertEquals(listOf(1.0, 1.0), ranksOf(m, "X"))
    }

    @Test
    @DisplayName("A saturating value function's equal values tie")
    fun equalValuesTie() {
        val capped = ValueFunctionIfc { 1.0 }
        val m = model(listOf("A", "B"), mapOf("X" to listOf(10.0, 900.0)), mapOf("X" to capped))
        assertEquals(listOf(1.0, 1.0), ranksOf(m, "X"))
    }

    @Test
    @DisplayName("A NaN value ranks last, and a metric of only NaN values has no best group")
    fun nanRanksLast() {
        val nanForB = ValueFunctionIfc { if (it.value == 20.0) Double.NaN else 1.0 - it.value / 2000.0 }
        val m = model(listOf("A", "B", "C"), mapOf("X" to listOf(30.0, 20.0, 10.0), "Y" to listOf(5.0, 5.0, 5.0)),
            mapOf("X" to nanForB, "Y" to ValueFunctionIfc { Double.NaN }))
        assertEquals(listOf(2.0, 3.0, 1.0), ranksOf(m, "X"))
        assertEquals(mapOf("A" to 0, "B" to 0, "C" to 1), m.alternativeFirstRankCounts(false).toMap(), "Y counts for nobody")
        assertFalse(ModaSnapshot.of(m).metric("Y")!!.hadTiedScores)
    }

    @Test
    @DisplayName("Alternatives tied for best each count the metric, under every method and either order")
    fun tiedBestEachCount() {
        for (method in Ranking.entries) {
            for (order in listOf(listOf("A", "B", "C"), listOf("C", "B", "A"))) {
                val scores = mapOf("A" to 10.0, "B" to 10.0, "C" to 40.0)
                val m = model(order, mapOf("X" to order.map { scores[it]!! }), method = method)
                val counts = m.alternativeFirstRankCounts(false, method).toMap()
                assertEquals(mapOf("A" to 1, "B" to 1, "C" to 0), counts, "$method, $order")
            }
        }
    }

    @Test
    @DisplayName("Rank frequencies are competition ranks, and fractional averages are exact")
    fun frequenciesAndAverages() {
        // a three-way tie for best on X; Y separates them
        val m = model(listOf("A", "B", "C"), mapOf("X" to listOf(5.0, 5.0, 5.0), "Y" to listOf(10.0, 20.0, 30.0)),
            method = Ranking.Fractional)
        assertEquals(listOf(2.0, 2.0, 2.0), ranksOf(m, "X"))
        val frequencies = m.alternativeMetricRankFrequencies(false)
        assertEquals(2.0, frequencies["A"]!!.frequency(1), "A is first on both metrics")
        assertEquals(1.0, frequencies["C"]!!.frequency(1), "C is tied first on X")
        val averages = m.alternativeAverageRanking(false).toMap()
        assertEquals(1.5, averages["A"]!!, 0.0)
        assertEquals(2.0, averages["B"]!!, 0.0)
        assertEquals(2.5, averages["C"]!!, 0.0)
        val overall = m.alternativeOverallValueData(Ranking.Fractional).associate { it.alternative to it.averageRank }
        assertEquals(averages, overall, "the overall data uses the method it is given")
        val ordinal = m.alternativeOverallValueData(Ranking.Ordinal).associate { it.alternative to it.averageRank }
        assertEquals(mapOf("A" to 1.0, "B" to 2.0, "C" to 3.0), ordinal)
    }

    @Test
    @DisplayName("The overall order and the Overall Rank column break ties by name")
    fun overallTiesByName() {
        val m = model(listOf("C", "A", "B"), mapOf("X" to listOf(10.0, 10.0, 50.0)))
        assertEquals(listOf("A", "C", "B"), m.sortedMultiObjectiveValuesByAlternative().map { it.first })
        assertEquals(mapOf("C" to 1, "A" to 1, "B" to 3), m.alternativeRankedByMultiObjectiveValue())
        assertEquals(setOf("A", "C"), m.topAlternativesByMultiObjectiveValue())
        val frame = m.alternativeResultsAsDataFrame()
        assertEquals(listOf(1.0, 1.0, 3.0), frame["Overall Rank"].values().toList())
    }

    @Test
    @DisplayName("The snapshot's ranks equal the model's under ties and NaN")
    fun snapshotRanksEqualTheModels() {
        val nanForB = ValueFunctionIfc { if (it.value == 20.0) Double.NaN else 1.0 - it.value / 2000.0 }
        for (method in Ranking.entries) {
            val m = model(listOf("A", "B", "C", "D"), mapOf("X" to listOf(30.0, 20.0, 10.0, 10.0), "Y" to listOf(7.0, 7.0, 9.0, 1.0)),
                mapOf("X" to nanForB), method)
            val snapshot = ModaSnapshot.of(m)
            val modelRanks = m.ranksByMetric().mapKeys { it.key.name }
            assertEquals(modelRanks, snapshot.ranksByMetric(), method.name)
        }
    }

    @Test
    @DisplayName("An analyzer replication with tied overall values counts both first")
    fun analyzerTiesCountBothFirst() {
        val data = listOf("A" to listOf(3.0, 2.0), "B" to listOf(3.0, 4.0)).flatMap { (alternative, reps) ->
            reps.mapIndexed { i, v ->
                WithinRepViewData(
                    exp_name = alternative, run_name = alternative, num_reps = 2, start_rep_id = 1, last_rep_id = 2,
                    stat_name = "Cost", rep_id = i + 1, rep_value = v
                )
            }
        }
        val analyzer = MODAAnalyzer(setOf("A", "B"), setOf(MODAAnalyzerData("Cost")), data)
        analyzer.analyze()
        val frequencies = analyzer.overallRankFrequenciesByAlternative()
        assertEquals(2.0, frequencies["A"]!!.frequency(1), "A ties the first replication and wins the second")
        assertEquals(1.0, frequencies["B"]!!.frequency(1), "B ties the first replication")
    }
}

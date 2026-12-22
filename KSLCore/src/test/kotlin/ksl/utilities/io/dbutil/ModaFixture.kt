package ksl.utilities.io.dbutil

import ksl.utilities.Interval
import ksl.utilities.moda.AdditiveMODAModel
import ksl.utilities.moda.LinearValueFunction
import ksl.utilities.moda.MODAAnalyzer
import ksl.utilities.moda.MODAAnalyzerData
import ksl.utilities.moda.Metric
import ksl.utilities.moda.MetricIfc
import ksl.utilities.moda.Score
import ksl.utilities.moda.ValueFunctionIfc

/** Small MODA models for the database tests, built from fixed numbers. */
object ModaFixture {

    /** An additive model of two metrics and three alternatives. */
    fun additiveModel(): AdditiveMODAModel {
        val cost = Metric("Cost", Interval(0.0, 20.0))
        val delay = Metric("Delay", Interval(0.0, 10.0))
        val model = AdditiveMODAModel(
            mapOf<MetricIfc, ValueFunctionIfc>(cost to LinearValueFunction(), delay to LinearValueFunction())
        )
        model.defineAlternatives(
            mapOf(
                "Alpha" to listOf(Score(cost, 10.0), Score(delay, 9.0)),
                "Beta" to listOf(Score(cost, 12.0), Score(delay, 7.5)),
                "Gamma" to listOf(Score(cost, 14.0), Score(delay, 6.0))
            )
        )
        return model
    }

    /** An analyzer of two responses over three alternatives and five replications, analyzed. */
    fun analyzer(): MODAAnalyzer {
        val alternatives = listOf("Alpha", "Beta", "Gamma")
        val responses = listOf("Cost", "Delay")
        val data = mutableListOf<WithinRepViewData>()
        for ((index, alternative) in alternatives.withIndex()) {
            for (response in responses) {
                for (rep in 1..5) {
                    val base = if (response == "Cost") 10.0 + 2.0 * index else 9.0 - 1.5 * index
                    data.add(
                        WithinRepViewData(
                            exp_name = alternative, run_name = "fixture", num_reps = 5, start_rep_id = 1,
                            last_rep_id = 5, stat_name = response, rep_id = rep, rep_value = base + 0.1 * rep
                        )
                    )
                }
            }
        }
        val analyzer = MODAAnalyzer(
            alternativeNames = alternatives.toSet(),
            responseDefinitions = responses.map { MODAAnalyzerData(it) }.toSet(),
            responseData = data
        )
        analyzer.analyze()
        return analyzer
    }
}

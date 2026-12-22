package ksl.utilities.distributions.fitting

import ksl.utilities.random.rvariable.GammaRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class PDFModelingResultsTieTest {

    private fun fitted(): PDFModelingResults {
        val data = GammaRV(2.0, 3.0, streamNum = 3).sample(200)
        val results = PDFModeler(data).estimateAndEvaluateScores()
        assertTrue(results.scoringResults.size >= 3, "the fit needs three estimators")
        return results
    }

    private fun reordered(results: PDFModelingResults, scoring: List<ScoringResult>) =
        PDFModelingResults(results.estimationResults, scoring, results.evaluationModel)

    @Test
    @DisplayName("Equal weighted values are ordered by average rank, then by name, whatever the order of the results")
    fun equalWeightedValuesBreakByAverageRankThenName() {
        val results = fitted()
        val (a, b, c) = results.scoringResults.take(3)
        val others = results.scoringResults.drop(3)
        others.forEach { it.weightedValue = 0.1; it.averageRanking = 9.0 }
        a.weightedValue = 0.5; a.averageRanking = 2.0
        b.weightedValue = 0.5; b.averageRanking = 1.0
        c.weightedValue = 0.5; c.averageRanking = 1.0
        val tiedFirst = listOf(b, c).sortedBy { it.name }
        for (order in listOf(listOf(a, b, c), listOf(c, b, a))) {
            val r = reordered(results, order + others)
            assertEquals(tiedFirst + a, r.resultsSortedByScoring.take(3))
            assertEquals(tiedFirst.first(), r.topResultByScore)
        }
    }

    @Test
    @DisplayName("Equal average ranks are ordered by weighted value, then by name, whatever the order of the results")
    fun equalAverageRanksBreakByWeightedValueThenName() {
        val results = fitted()
        val (a, b, c) = results.scoringResults.take(3)
        val others = results.scoringResults.drop(3)
        others.forEach { it.weightedValue = 0.1; it.averageRanking = 9.0 }
        a.averageRanking = 1.5; a.weightedValue = 0.2
        b.averageRanking = 1.5; b.weightedValue = 0.9
        c.averageRanking = 1.5; c.weightedValue = 0.9
        val tiedFirst = listOf(b, c).sortedBy { it.name }
        for (order in listOf(listOf(a, b, c), listOf(c, b, a))) {
            val r = reordered(results, order + others)
            assertEquals(tiedFirst + a, r.resultsSortedByAvgRanking.take(3))
            assertEquals(tiedFirst.first(), r.topResultByRanking)
            assertEquals(tiedFirst.first().rvType, r.topRVTypeByRanking)
        }
    }

    @Test
    @DisplayName("Tied estimators share the best rank among them, by score and by average rank")
    fun tiedEstimatorsShareTheirRank() {
        val results = fitted()
        val (a, b, c) = results.scoringResults.take(3)
        val others = results.scoringResults.drop(3)
        others.forEach { it.weightedValue = 0.1; it.averageRanking = 9.0 }
        a.weightedValue = 0.5; a.averageRanking = 2.0
        b.weightedValue = 0.9; b.averageRanking = 1.0
        c.weightedValue = 0.9; c.averageRanking = 1.0
        val byScore = results.resultsAndRanksByScore()
        assertEquals(listOf(1, 1, 3), listOf(b, c, a).map { byScore.getValue(it) })
        val byAverage = results.resultsAndRanksByAvgRanking()
        assertEquals(listOf(1, 1, 3), listOf(b, c, a).map { byAverage.getValue(it) })
        assertEquals(1, results.rank(c.estimationResult))
        assertEquals(3, results.rank(a.estimationResult))
    }
}

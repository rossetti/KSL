package ksl.utilities.moda

import ksl.utilities.Interval
import ksl.utilities.io.dbutil.WithinRepViewData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DomainRecommendationTest {

    private fun assertInterval(lower: Double, upper: Double, actual: Interval) {
        assertEquals(lower, actual.lowerLimit, 1e-12 * maxOf(1.0, kotlin.math.abs(lower)), "lower limit of $actual")
        assertEquals(upper, actual.upperLimit, 1e-12 * maxOf(1.0, kotlin.math.abs(upper)), "upper limit of $actual")
    }

    @Test
    @DisplayName("A fractional response keeps its own scale")
    fun aFractionalResponseKeepsItsScale() {
        // four values: the margin is min(1/3, 0.25) of the spread 0.03 at each end
        assertInterval(0.0125, 0.0575, MODAAnalyzer.recommendDomainInterval(listOf(0.02, 0.03, 0.04, 0.05)))
    }

    @Test
    @DisplayName("Two values that differ use the capped margin, without rounding")
    fun twoValuesUseTheCappedMargin() {
        assertInterval(0.0125, 0.0575, MODAAnalyzer.recommendDomainInterval(listOf(0.02, 0.05)))
    }

    @Test
    @DisplayName("A constant response gets a centred domain, whatever its scale")
    fun aConstantResponseGetsACentredDomain() {
        assertInterval(2.5, 3.5, MODAAnalyzer.recommendDomainInterval(List(8) { 3.0 }))
        assertInterval(-0.5, 0.5, MODAAnalyzer.recommendDomainInterval(List(8) { 0.0 }))
        assertInterval(1e-13 - 0.5, 1e-13 + 0.5, MODAAnalyzer.recommendDomainInterval(List(8) { 1e-13 }))
    }

    @Test
    @DisplayName("Values that differ at a tiny scale are not judged tied")
    fun tinyValuesThatDifferAreNotTied() {
        // three values: the margin is min(1/2, 0.25) of the spread 2e-13
        assertInterval(0.5e-13, 3.5e-13, MODAAnalyzer.recommendDomainInterval(listOf(1e-13, 2e-13, 3e-13)))
    }

    @Test
    @DisplayName("Non-finite values are left out, and data with no finite value is refused with a check")
    fun noFiniteValueIsRefused() {
        assertInterval(0.75, 2.25, MODAAnalyzer.recommendDomainInterval(listOf(1.0, Double.NaN, 2.0, Double.POSITIVE_INFINITY)))
        val none = listOf(Double.NaN, Double.POSITIVE_INFINITY)
        assertFalse(MODAAnalyzer.canRecommendDomainInterval(none))
        assertFalse(MODAAnalyzer.canRecommendDomainInterval(DoubleArray(0)))
        assertTrue(MODAAnalyzer.canRecommendDomainInterval(doubleArrayOf(Double.NaN, 4.0)))
        assertThrows<IllegalArgumentException> { MODAAnalyzer.recommendDomainInterval(none) }
        assertNotNull(MODAAnalyzer.domainProblem(Interval(0.0, Double.MAX_VALUE), none))
    }

    @Test
    @DisplayName("A domain problem names the first value below a declared floor")
    fun aDomainProblemNamesAValueBelowTheFloor() {
        val default = Interval(0.0, Double.MAX_VALUE)
        val wholly = MODAAnalyzer.domainProblem(default, listOf(-3.0, -2.0, -1.0))
        assertNotNull(wholly)
        assertTrue("-3.0" in wholly!!, wholly)
        val partly = MODAAnalyzer.domainProblem(default, listOf(2.0, -1.0, 3.0))
        assertNotNull(partly)
        assertTrue("-1.0" in partly!!, partly)
        assertNull(MODAAnalyzer.domainProblem(default, listOf(2.0, 1.0, 3.0)))
        assertNull(MODAAnalyzer.domainProblem(Interval(-10.0, Double.MAX_VALUE), listOf(-3.0, -2.0)))
    }

    private fun data(values: Map<String, Map<String, List<Double>>>): List<WithinRepViewData> =
        values.flatMap { (alternative, responses) ->
            responses.flatMap { (response, reps) ->
                reps.mapIndexed { i, v ->
                    WithinRepViewData(
                        exp_name = alternative, run_name = alternative, num_reps = reps.size, start_rep_id = 1,
                        last_rep_id = reps.size, stat_name = response, rep_id = i + 1, rep_value = v
                    )
                }
            }
        }

    @Test
    @DisplayName("The analyzer refuses a response whose data lies below a declared floor, and the check names it")
    fun theAnalyzerRefusesDataBelowTheFloor() {
        val definitions = setOf(MODAAnalyzerData("Profit"), MODAAnalyzerData("Loss"), MODAAnalyzerData("Cost"))
        val responseData = data(
            mapOf(
                "A" to mapOf("Profit" to listOf(-3.0, -2.0), "Loss" to listOf(1.0, -1.0), "Cost" to listOf(4.0, 5.0)),
                "B" to mapOf("Profit" to listOf(-1.0, -2.0), "Loss" to listOf(2.0, 3.0), "Cost" to listOf(6.0, 7.0))
            )
        )
        val problems = MODAAnalyzer.domainProblems(setOf("A", "B"), definitions, responseData)
        assertEquals(setOf("Profit", "Loss"), problems.keys)
        val e = assertThrows<IllegalArgumentException> { MODAAnalyzer(setOf("A", "B"), definitions, responseData) }
        assertTrue("Profit" in e.message!! && "Loss" in e.message!!, e.message)
    }

    @Test
    @DisplayName("The analyzer completes a domain from the data it scores, and scores an infinite value as the worst")
    fun theAnalyzerUsesTheDataItScores() {
        val definitions = setOf(MODAAnalyzerData("Cost"))
        // C is not in the study: its large values must not widen the domain
        val responseData = data(
            mapOf(
                "A" to mapOf("Cost" to listOf(1.0, Double.POSITIVE_INFINITY)),
                "B" to mapOf("Cost" to listOf(3.0, 2.0)),
                "C" to mapOf("Cost" to listOf(100.0, 200.0))
            )
        )
        val analyzer = MODAAnalyzer(setOf("A", "B"), definitions, responseData)
        analyzer.analyze()
        val rep2 = analyzer.modaByReplication[2]!!
        val metric = rep2.metrics.single()
        // A, B scored 1, 3 and inf, 2: finite values 1, 2, 3 give the upper limit 3 + 0.25 * 2
        assertEquals(3.5, metric.domain.upperLimit, 1e-12)
        assertEquals(0.0, rep2.valuesByAlternative("A").values.single(), 1e-12, "the infinite cost is the worst score")
    }

    @Test
    @DisplayName("Records of an experiment outside the study do not change which of the study's records the analyzer scores")
    fun unrelatedExperimentsDoNotAffectTheAnalyzer() {
        fun rec(alternative: String, reps: Int, rep: Int, value: Double) = ksl.utilities.io.dbutil.WithinRepViewData(
            exp_name = alternative, run_name = alternative, num_reps = reps, start_rep_id = 1, last_rep_id = reps,
            stat_name = "Cost", rep_id = rep, rep_value = value
        )
        val study = listOf("A", "B").flatMap { a -> (1..3).map { r -> rec(a, 3, r, r + if (a == "A") 1.0 else 4.0) } }
        val unrelated = listOf(rec("X", 1, 1, 100.0))
        // an unrelated experiment with one replication used to leave the study no records, refusing it
        org.junit.jupiter.api.assertDoesNotThrow {
            MODAAnalyzer(setOf("A", "B"), setOf(MODAAnalyzerData("Cost")), study + unrelated)
        }
        org.junit.jupiter.api.Assertions.assertEquals(
            MODAAnalyzer.domainProblems(setOf("A", "B"), setOf(MODAAnalyzerData("Cost")), study),
            MODAAnalyzer.domainProblems(setOf("A", "B"), setOf(MODAAnalyzerData("Cost")), study + unrelated)
        )
    }
}

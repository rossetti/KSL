package ksl.utilities.queueing

import ksl.utilities.distributions.StudentT
import ksl.utilities.statistic.Statistic
import org.junit.jupiter.api.Test
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The comparison's rules, case by case for each kind of value and each verdict, and the load
 * screen.
 */
class AnalyticComparisonTest {

    private val n = 10

    /** An estimate of [average] whose 95% half-width over [n] replications is [halfWidth]. */
    private fun est(average: Double, halfWidth: Double, count: Int = n): SimulationEstimate {
        val t = StudentT.invCDF(count - 1.0, 0.975)
        return SimulationEstimate("x", average, halfWidth * sqrt(count.toDouble()) / t, count)
    }

    private val exact = AnalyticValue(10.0, ValueKind.EXACT_STEADY_STATE)
    private val longRun = RunContext(lengthOfReplication = 1.0e6, warmUpLength = 1.0e5)

    private fun verdict(e: SimulationEstimate, v: AnalyticValue, run: RunContext = longRun, o: ComparisonOptions = ComparisonOptions()) =
        AnalyticComparison.compare(e, v, run, o)

    @Test
    fun exactValues() {
        // tolerance 0.5 around 10
        val agrees = verdict(est(10.2, 0.1), exact)
        assertEquals(Verdict.AGREES, agrees.verdict)
        assertEquals(false, agrees.containsValue) // agrees while the interval excludes the value
        assertEquals(0.5, agrees.tolerance, 1e-12)
        assertEquals(0.02, agrees.relativeDifference!!, 1e-12)
        assertEquals(Verdict.DISAGREES, verdict(est(11.0, 0.1), exact).verdict)
        val straddles = verdict(est(10.4, 0.3), exact)
        assertEquals(Verdict.CANNOT_JUDGE, straddles.verdict)
        assertNotNull(straddles.replicationsToDecide)
        assertTrue(straddles.replicationsToDecide!! > n)
        val wide = verdict(est(10.0, 1.0), exact)
        assertEquals(Verdict.CANNOT_JUDGE, wide.verdict)
        assertEquals(true, wide.containsValue) // contains the value and still cannot judge
        // a different detectable difference
        assertEquals(Verdict.DISAGREES, verdict(est(10.2, 0.1), exact, o = ComparisonOptions(detectableDifference = 0.01)).verdict)
        // a negative value
        assertEquals(Verdict.AGREES, verdict(est(-10.1, 0.1), AnalyticValue(-10.0, ValueKind.EXACT_STEADY_STATE)).verdict)
    }

    @Test
    fun approximationsUseTheirBand() {
        val approx = AnalyticValue(10.0, ValueKind.APPROXIMATION)
        assertEquals(Verdict.AGREES, verdict(est(10.8, 0.1), approx).verdict)
        assertEquals(Verdict.DISAGREES, verdict(est(10.8, 0.1), exact).verdict)
        assertEquals(Verdict.DISAGREES, verdict(est(10.8, 0.1), approx.copy(band = 0.05)).verdict)
        assertEquals(1.0, verdict(est(10.8, 0.1), approx).tolerance, 1e-12)
    }

    @Test
    fun boundsAreOneSided() {
        val upper = AnalyticValue(10.0, ValueKind.BOUND, BoundSide.UPPER)
        assertEquals(Verdict.AGREES, verdict(est(5.0, 0.1), upper).verdict)
        assertEquals(Verdict.DISAGREES, verdict(est(12.0, 0.1), upper).verdict)
        val lower = AnalyticValue(10.0, ValueKind.BOUND, BoundSide.LOWER)
        assertEquals(Verdict.AGREES, verdict(est(20.0, 0.1), lower).verdict)
        assertEquals(Verdict.DISAGREES, verdict(est(5.0, 0.1), lower).verdict)
        // the transient rule is for steady-state values only
        assertEquals(Verdict.AGREES, verdict(est(5.0, 0.1), upper.copy(relaxationTime = 100.0), RunContext(10.0, 0.0)).verdict)
        assertFailsWith<IllegalArgumentException> { AnalyticValue(10.0, ValueKind.BOUND) }
    }

    @Test
    fun aValueOfZero() {
        val zero = AnalyticValue(0.0, ValueKind.EXACT_STEADY_STATE)
        val r = verdict(est(0.0, 1e-8), zero)
        assertEquals(Verdict.AGREES, r.verdict)
        assertNull(r.relativeDifference)
        assertEquals(1e-6, r.tolerance)
        assertEquals(Verdict.DISAGREES, verdict(est(0.1, 1e-3), zero).verdict)
    }

    @Test
    fun tooFewReplications() {
        val one = verdict(SimulationEstimate("x", 10.0, Double.NaN, 1), exact)
        assertEquals(Verdict.CANNOT_JUDGE, one.verdict)
        assertNull(one.interval)
        assertNull(one.containsValue)
        assertEquals(Verdict.CANNOT_JUDGE, verdict(SimulationEstimate("x", 10.0, Double.NaN, 5), exact).verdict)
    }

    @Test
    fun theTransientRule() {
        val v = exact.copy(relaxationTime = 10.0)
        val e = est(10.0, 0.1)
        // shorter than one relaxation time after warm-up
        assertEquals(Verdict.TRANSIENT, verdict(e, v, RunContext(5.0, 0.0)).verdict)
        // no warm-up of 3 tau and a run under 4 tau/delta = 800
        assertEquals(Verdict.TRANSIENT, verdict(e, v, RunContext(100.0, 0.0)).verdict)
        // a run of 4 tau/delta needs no warm-up
        assertEquals(Verdict.AGREES, verdict(e, v, RunContext(1000.0, 0.0)).verdict)
        // a warm-up of 3 tau suffices
        assertEquals(Verdict.AGREES, verdict(e, v, RunContext(200.0, 40.0)).verdict)
        // tau unknown: no warm-up is transient; a warm-up leaves the rule unapplied, with a note
        assertEquals(Verdict.TRANSIENT, verdict(e, exact, RunContext(1.0e6, 0.0)).verdict)
        val unapplied = verdict(e, exact, RunContext(1.0e6, 5.0))
        assertEquals(Verdict.AGREES, unapplied.verdict)
        assertTrue(unapplied.notes.any { it.contains("not applied") })
        // unknown length or warm-up
        val unknown = verdict(e, v, RunContext())
        assertEquals(Verdict.AGREES, unknown.verdict)
        assertTrue(unknown.notes.any { it.contains("run length and warm-up is unknown") })
        // measured inputs are noted
        assertTrue(verdict(e, v, longRun.copy(inputsMeasured = true)).notes.any { it.contains("measured") })
    }

    @Test
    fun aFamilyOfChecks() {
        // agrees at 95%, but the Bonferroni interval for three checks reaches past the tolerance
        val edge = est(10.3, 0.19)
        val checks = listOf(
            ComparisonCheck(edge, exact, longRun),
            ComparisonCheck(est(11.0, 0.1), exact, longRun),
            ComparisonCheck(est(10.0, 0.1), exact, longRun)
        )
        val report = AnalyticComparison.compareAll(checks)
        assertEquals(3, report.familySize)
        assertEquals(1.0 - 0.05 / 3, report.adjustedLevel, 1e-12)
        assertEquals(listOf(Verdict.AGREES, Verdict.DISAGREES, Verdict.AGREES), report.results.map { it.verdict })
        assertEquals(listOf(Verdict.CANNOT_JUDGE, Verdict.DISAGREES, Verdict.AGREES), report.adjustedResults.map { it.verdict })
        assertEquals(2, report.counts[Verdict.AGREES])
        assertEquals(1, report.adjustedCounts[Verdict.CANNOT_JUDGE])
        assertEquals(3 * 0.05 / 2, report.expectedChanceDisagreements, 1e-12)
        assertTrue(report.summary().contains("Bonferroni"))
        assertFailsWith<IllegalArgumentException> { AnalyticComparison.compareAll(emptyList()) }
    }

    @Test
    fun valuesAndEstimatesFromTheirSources() {
        val q = MMcQueue(1.0, 1.6, 2)
        val w = AnalyticValue.of(q, QueueingMeasure.TIME_IN_SYSTEM)
        assertEquals(q.expectedTimeInSystem, w.value)
        assertEquals(ValueKind.EXACT_STEADY_STATE, w.kind)
        assertEquals(q.relaxationTime, w.relaxationTime)
        assertEquals("M/M/c W", w.source)
        assertEquals(ValueKind.APPROXIMATION, AnalyticValue.of(WhittGGcQueue(1.0, 1.6, 2), QueueingMeasure.WAIT_IN_QUEUE).kind)
        val s = Statistic("W", doubleArrayOf(1.0, 2.0, 3.0, 4.0))
        val e = SimulationEstimate.of(s)
        assertEquals(SimulationEstimate("W", 2.5, s.standardDeviation, 4), e)
        assertTrue(verdict(est(10.2, 0.1), exact).summary().contains("agrees"))
    }

    @Test
    fun theLoadScreen() {
        val result = LoadScreen().screen(
            listOf(
                StationLoad("A", 1.0, 0.5, 1.0),
                StationLoad("B", 2.0, 0.95, 2.0),
                StationLoad("C", 3.0, 1.0, 2.5),
                StationLoad("Shift", 1.0, 1.2, 1.5) // capacity a time average
            )
        )
        assertEquals(listOf("C", "B", "Shift", "A"), result.stations.map { it.station.name })
        assertEquals(StationLoadLevel.AT_OR_ABOVE_CAPACITY, result.stations[0].level)
        assertEquals(StationLoadLevel.HEAVY, result.stations[1].level)
        assertEquals(StationLoadLevel.LIGHT, result.stations[2].level)
        assertEquals(0.8, result.stations[2].utilization, 1e-12)
        assertEquals("C", result.highestUtilization.station.name)
        assertEquals(listOf("C"), result.atOrAboveCapacity.map { it.station.name })
        assertEquals(listOf("B"), result.heavy.map { it.station.name })
        assertEquals(StationLoadLevel.HEAVY, LoadScreen(0.7).screen(listOf(StationLoad("S", 1.0, 1.2, 1.5))).stations[0].level)
        // exactly 1 is at capacity
        assertEquals(StationLoadLevel.AT_OR_ABOVE_CAPACITY, LoadScreen().screen(listOf(StationLoad("S", 1.0, 1.0, 1.0))).stations[0].level)
        assertTrue(result.summary().contains("does not say where waiting is longest"))
        assertFailsWith<IllegalArgumentException> { LoadScreen().screen(emptyList()) }
        assertFailsWith<IllegalArgumentException> { StationLoad("X", 1.0, 1.0, 0.0) }
        assertFailsWith<IllegalArgumentException> { LoadScreen(1.0) }
        assertFalse(result.summary().contains("No station is at or above capacity"))
    }
}

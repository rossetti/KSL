package ksl.utilities.queueing

import org.junit.jupiter.api.Test
import kotlin.math.exp
import kotlin.math.ln
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Inputs at the edges: SCVs of zero, far more servers than the load, infinite inputs,
 * malformed simulation estimates and run descriptions, and extreme overload of a finite queue.
 */
class QueueingEdgeCasesTest {

    @Test
    fun anApproximationWithConstantTimesCanBeCompared() {
        val dd1 = KingmanGG1Queue(0.5, 1.0, 0.0, 0.0)
        assertEquals(0.0, dd1.relaxationTime)
        val v = AnalyticValue.of(dd1, QueueingMeasure.WAIT_IN_QUEUE)
        val result = AnalyticComparison.compare(
            SimulationEstimate("Wq", 0.0, 0.0, 10), v, RunContext(100.0, 0.0)
        )
        assertEquals(Verdict.AGREES, result.verdict, result.summary())
    }

    @Test
    fun stateProbabilitiesWithFarMoreServersThanTheLoad() {
        // with c far above the load, M/M/c is Poisson(load) to within the tail beyond c
        val q = MMcQueue(100.0, 1.0, 1000)
        val poisson100 = exp(100 * ln(100.0) - 100.0 - ksl.utilities.distributions.Gamma.logGammaFunction(101.0))
        assertEquals(poisson100, q.probabilityOfN(100), 1e-9 * poisson100) // the logs are near 360, so rounding is relative 1e-10
        assertEquals(1.0, (0..1500).sumOf { q.probabilityOfN(it) }, 1e-12)
        assertEquals(exp(-1.0), MMcQueue(1.0, 1.0, 200).probabilityOfN(0), 1e-12)
        assertEquals(100.0, (0..1500).sumOf { it * q.probabilityOfN(it) }, 1e-8)
    }

    @Test
    fun infiniteInputsAreRefusedAndTheirChecksSayFalse() {
        val inf = Double.POSITIVE_INFINITY
        assertFalse(MMcKQueue.isValid(inf, 1.0, 1, 2))
        assertFalse(MMcKQueue.isValid(1.0, Double.NaN, 1, 2))
        assertFailsWith<IllegalArgumentException> { MMcKQueue(inf, 1.0, 1, 2) }
        assertFailsWith<IllegalArgumentException> { ErlangLossQueue(inf, 1.0, 2) }
        assertFailsWith<IllegalArgumentException> { ErlangFunctions.erlangB(2, inf) }
        assertFalse(ErlangFunctions.isErlangCDefined(2, Double.NaN))
        assertFalse(GGApproximation.isStable(1.0, 0.5, 1, inf, 1.0))
        assertFailsWith<IllegalArgumentException> { WhittGGcQueue(1.0, 0.5, 1, inf, 1.0) }
        assertFalse(MG1Queue.isStable(0.5, 1.0, inf))
        assertFailsWith<IllegalArgumentException> { MG1Queue(0.5, 1.0, inf) }
        assertFailsWith<IllegalArgumentException> { MGInfinityQueue(inf, 1.0) }
        assertFailsWith<IllegalArgumentException> { FiniteSourceQueue(inf, 1.0, 1, 3) }
        assertFailsWith<IllegalArgumentException> { MM1Queue(Double.NaN, 1.0) }
        assertFailsWith<IllegalArgumentException> { StationLoad("X", inf, 1.0, 1.0) }
        assertFailsWith<IllegalArgumentException> { ErlangFunctions.minServers(inf, 0.2) }
    }

    @Test
    fun malformedEstimatesAndRunsAreRefused() {
        assertFailsWith<IllegalArgumentException> { SimulationEstimate("x", 1.0, -1.0, 10) }
        assertFailsWith<IllegalArgumentException> { SimulationEstimate("x", 1.0, Double.POSITIVE_INFINITY, 10) }
        assertFailsWith<IllegalArgumentException> { SimulationEstimate("x", Double.POSITIVE_INFINITY, 1.0, 10) }
        assertFailsWith<IllegalArgumentException> { SimulationEstimate("x", 1.0, 1.0, -1) }
        assertFailsWith<IllegalArgumentException> { RunContext(-1.0, 0.0) }
        assertFailsWith<IllegalArgumentException> { RunContext(Double.NaN, 0.0) }
        assertFailsWith<IllegalArgumentException> { RunContext(10.0, -1.0) }
        assertFailsWith<IllegalArgumentException> { RunContext(10.0, 20.0) }
        // what a statistic of no observations gives is still accepted
        SimulationEstimate("x", Double.NaN, Double.NaN, 0)
    }

    @Test
    fun anUndefinedStandardDeviationIsNotCalledTooFewReplications() {
        val exact = AnalyticValue(10.0, ValueKind.EXACT_STEADY_STATE)
        val result = AnalyticComparison.compare(SimulationEstimate("x", 10.0, Double.NaN, 30), exact)
        assertEquals(Verdict.CANNOT_JUDGE, result.verdict)
        assertFalse(result.notes.any { it.contains("too few") }, result.notes.toString())
        assertTrue(result.notes.any { it.contains("not a number") }, result.notes.toString())
    }

    @Test
    fun aFiniteQueueAtAnExtremeOverloadKeepsItsServerBusy() {
        val q = MMcKQueue(1.0e17, 1.0, 1, 2)
        assertEquals(1.0, q.utilization, 1e-6)
        assertTrue(q.expectedTimeInSystem.isFinite() && q.expectedWaitInQueue.isFinite())
        assertEquals(1.0, q.expectedNumberBusy, 1e-6)
    }
}

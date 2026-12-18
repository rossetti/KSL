package ksl.utilities.queueing

import ksl.modeling.nhpp.NHPPPiecewiseRateFunctionEventGenerator
import ksl.modeling.nhpp.PiecewiseConstantRateFunction
import ksl.modeling.variable.RandomVariable
import ksl.modeling.variable.TWResponse
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.distributions.Constant
import ksl.utilities.distributions.Exponential
import ksl.utilities.distributions.Gamma
import ksl.utilities.distributions.Lognormal
import ksl.utilities.distributions.Normal
import ksl.utilities.distributions.Poisson
import ksl.utilities.distributions.Uniform
import ksl.utilities.random.rvariable.LognormalRV
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The infinite-server station under a piecewise-constant arrival rate, checked against forms
 * computed apart from it, and the comparison's rule for a time-dependent value, including a
 * seeded simulation with NHPP arrivals.
 */
class MtGInfinityQueueTest {

    private val day = PiecewiseConstantRateFunction(doubleArrayOf(2.0, 3.0, 3.0), doubleArrayOf(5.0, 15.0, 8.0))

    private fun assertClose(expected: Double, actual: Double, rel: Double, what: String) {
        assertTrue(abs(expected - actual) <= rel * maxOf(1.0, abs(expected)), "$what: expected $expected, got $actual")
    }

    @Test
    fun oneRateHeldForeverGivesLambdaTimesHAndTendsToLambdaES() {
        val flat = PiecewiseConstantRateFunction(doubleArrayOf(10.0), doubleArrayOf(4.0))
        val q = MtGInfinityQueue(flat, Exponential(2.0))
        for (t in listOf(0.0, 0.5, 3.0, 9.9, 25.0)) {
            assertClose(4.0 * 2.0 * (1.0 - exp(-t / 2.0)), q.expectedNumberInSystem(t), 1e-12, "m($t)")
        }
        assertClose(8.0, q.expectedNumberInSystem(200.0), 1e-12, "the steady state of M/G/inf")
        val ln = MtGInfinityQueue(flat, Lognormal(1.5, 2.0))
        assertClose(4.0 * 1.5, ln.expectedNumberInSystem(500.0), 1e-8, "lognormal service tends to lambda E(S)")
    }

    /** Solves m' = lambda(t) - m/mu interval by interval, exactly. */
    private fun exponentialByOde(rates: List<Pair<Double, Double>>, mu: Double, t: Double): Double {
        var m = 0.0
        var now = 0.0
        for ((duration, rate) in rates) {
            val end = minOf(now + duration, t)
            m = rate * mu + (m - rate * mu) * exp(-(end - now) / mu)
            now = end
            if (now >= t) break
        }
        return m
    }

    @Test
    fun exponentialServiceMatchesTheDifferentialEquation() {
        val q = MtGInfinityQueue(day, Exponential(1.5), lastRate = 2.0)
        val pieces = listOf(2.0 to 5.0, 3.0 to 15.0, 3.0 to 8.0, 1000.0 to 2.0)
        for (t in listOf(0.7, 2.0, 3.3, 5.0, 7.9, 8.0, 12.0)) {
            assertClose(exponentialByOde(pieces, 1.5, t), q.expectedNumberInSystem(t), 1e-10, "m($t)")
        }
    }

    @Test
    fun constantServiceCountsTheArrivalsOfTheLastServiceTime() {
        val q = MtGInfinityQueue(day, Constant(1.25))
        for (t in listOf(0.5, 1.25, 2.6, 4.0, 6.3, 8.0)) {
            val expected = day.cumulativeRate(t) - day.cumulativeRate(maxOf(0.0, t - 1.25))
            assertClose(expected, q.expectedNumberInSystem(t), 1e-12, "m($t)")
            assertClose(expected, q.expectedArrivals(maxOf(0.0, t - 1.25) , t).takeIf { t > 0.0 } ?: 0.0, 1e-12, "arrivals")
        }
    }

    @Test
    fun theNumericalPathMatchesClosedForms() {
        // uniform service on (0, b): H(x) = x - x^2/(2b) up to b, then b/2
        val flat = PiecewiseConstantRateFunction(doubleArrayOf(10.0), doubleArrayOf(3.0))
        val u = MtGInfinityQueue(flat, Uniform(0.0, 4.0))
        for (t in listOf(0.3, 1.0, 2.5, 3.99, 4.0, 7.0, 31.0)) {
            val h = if (t <= 4.0) t - t * t / 8.0 else 2.0
            assertClose(3.0 * h, u.expectedNumberInSystem(t), 1e-9, "uniform m($t)")
        }
        // an exponential sent down the numerical path, as a gamma of shape 1
        val viaGamma = MtGInfinityQueue(day, Gamma(1.0, 1.5))
        val exact = MtGInfinityQueue(day, Exponential(1.5))
        for (t in listOf(0.7, 2.0, 5.5, 8.0, 13.0, 30.0)) {
            assertClose(exact.expectedNumberInSystem(t), viaGamma.expectedNumberInSystem(t), 1e-8, "m($t)")
        }
        assertClose(exact.timeAverageNumberInSystem(1.0, 20.0), viaGamma.timeAverageNumberInSystem(1.0, 20.0), 1e-8, "window")
        // past the gamma's horizon, where old arrivals are skipped
        assertClose(exact.expectedNumberInSystem(170.0), viaGamma.expectedNumberInSystem(170.0), 1e-8, "m(170)")
        assertClose(exact.timeAverageNumberInSystem(100.0, 180.0), viaGamma.timeAverageNumberInSystem(100.0, 180.0), 1e-8, "late window")
    }

    @Test
    fun aRepeatingPatternAndALastRateMatchTheFunctionWrittenOut() {
        val unrolled = PiecewiseConstantRateFunction(
            doubleArrayOf(2.0, 3.0, 3.0, 2.0, 3.0, 3.0, 2.0, 3.0, 3.0),
            doubleArrayOf(5.0, 15.0, 8.0, 5.0, 15.0, 8.0, 5.0, 15.0, 8.0)
        )
        val extended = PiecewiseConstantRateFunction(doubleArrayOf(2.0, 3.0, 3.0, 100.0), doubleArrayOf(5.0, 15.0, 8.0, 1.0))
        for (service in listOf(Exponential(1.5), Constant(2.5), Lognormal(1.5, 2.0))) {
            val repeating = MtGInfinityQueue(day, service)
            val written = MtGInfinityQueue(unrolled, service, lastRate = 0.0)
            val withLast = MtGInfinityQueue(day, service, lastRate = 1.0)
            val writtenLast = MtGInfinityQueue(extended, service, lastRate = 1.0)
            for (t in listOf(1.0, 7.5, 9.0, 15.2, 23.9)) {
                assertClose(written.expectedNumberInSystem(t), repeating.expectedNumberInSystem(t), 1e-8, "repeat m($t)")
                assertClose(writtenLast.expectedNumberInSystem(t), withLast.expectedNumberInSystem(t), 1e-8, "last m($t)")
            }
            assertClose(written.timeAverageNumberInSystem(3.0, 23.0), repeating.timeAverageNumberInSystem(3.0, 23.0), 1e-8, "repeat window")
            assertClose(written.expectedArrivals(1.0, 20.0), repeating.expectedArrivals(1.0, 20.0), 1e-12, "repeat arrivals")
            assertClose(writtenLast.timeAverageNumberInSystem(3.0, 40.0), withLast.timeAverageNumberInSystem(3.0, 40.0), 1e-8, "last window")
            assertClose(writtenLast.expectedArrivals(6.0, 40.0), withLast.expectedArrivals(6.0, 40.0), 1e-12, "last arrivals")
        }
        val stops = MtGInfinityQueue(day, Constant(1.0), lastRate = 0.0)
        assertEquals(0.0, stops.expectedNumberInSystem(9.5), "no arrivals after the pattern with a last rate of 0")
    }

    @Test
    fun changingTheServiceDistributionAfterwardsDoesNotChangeTheModel() {
        val exponential = Exponential(1.5)
        val q = MtGInfinityQueue(day, exponential)
        val before = q.expectedNumberInSystem(5.0)
        exponential.mean = 3.0
        assertEquals(before, q.expectedNumberInSystem(5.0), "exponential")
        assertEquals(1.5, q.serviceDistribution.mean(), "the model reports the distribution it computes with")
        val lognormal = Lognormal(1.5, 2.0)
        val ln = MtGInfinityQueue(day, lognormal)
        val lnBefore = ln.expectedNumberInSystem(5.0)
        lognormal.parameters(3.0, 2.0)
        assertEquals(lnBefore, ln.expectedNumberInSystem(5.0), "lognormal after its integrals were cached")
    }

    @Test
    fun theNumberAtATimeIsPoissonWithMeanM() {
        val q = MtGInfinityQueue(day, Lognormal(1.5, 2.0))
        val m = q.expectedNumberInSystem(5.0)
        val probabilities = (0..200).map { q.probabilityOfN(it, 5.0) }
        assertClose(1.0, probabilities.sum(), 1e-10, "sum")
        assertClose(m, probabilities.withIndex().sumOf { (n, p) -> n * p }, 1e-10, "mean")
        assertEquals(0.0, q.probabilityOfN(-1, 5.0))
        assertEquals(1.0, q.probabilityOfN(0, 0.0), "empty at time 0")
    }

    @Test
    fun windowAveragesMatchADirectSum() {
        for (service in listOf(Exponential(1.5), Constant(1.25), Lognormal(1.5, 2.0))) {
            val q = MtGInfinityQueue(day, service)
            for ((s, e) in listOf(0.0 to 8.0, 1.0 to 8.0, 2.5 to 6.1, 5.0 to 30.0)) {
                val n = 4_000
                val step = (e - s) / n
                var sum = 0.0
                for (i in 0 until n) sum += q.expectedNumberInSystem(s + (i + 0.5) * step)
                assertClose(sum / n, q.timeAverageNumberInSystem(s, e), 1e-5, "$service over ($s, $e)")
            }
        }
    }

    @Test
    fun theConditionsAreCheckedAtTheirBoundaries() {
        assertTrue(MtGInfinityQueue.isValid(Exponential(1.0)))
        assertTrue(MtGInfinityQueue.isValid(Constant(1.0), 0.0))
        assertFalse(MtGInfinityQueue.isValid(Constant(0.0)), "a mean of 0")
        assertFalse(MtGInfinityQueue.isValid(Normal(10.0, 1.0)), "a domain below 0, though its mass there is tiny")
        assertFalse(MtGInfinityQueue.isValid(Uniform(-1.0, 3.0)), "a domain below 0")
        assertTrue(MtGInfinityQueue.isValid(Uniform(0.5, 3.0)), "a domain that starts above 0")
        assertFalse(MtGInfinityQueue.isValid(Poisson(2.0)), "a discrete distribution other than a constant")
        assertFalse(MtGInfinityQueue.isValid(Exponential(1.0), -1.0), "a negative last rate")
        assertFalse(MtGInfinityQueue.isValid(Exponential(1.0), Double.POSITIVE_INFINITY), "an infinite last rate")
        assertFailsWith<IllegalArgumentException> { MtGInfinityQueue(day, Normal(10.0, 1.0)) }
        assertFailsWith<IllegalArgumentException> { MtGInfinityQueue(day, Exponential(1.0), -1.0) }
        val q = MtGInfinityQueue(day, Exponential(1.0))
        assertFailsWith<IllegalArgumentException> { q.expectedNumberInSystem(-1.0) }
        assertFailsWith<IllegalArgumentException> { q.expectedNumberInSystem(Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { q.timeAverageNumberInSystem(2.0, 2.0) }
        assertFailsWith<IllegalArgumentException> { q.expectedArrivals(-1.0, 2.0) }
        assertTrue(MtGInfinityQueue.isValidTime(0.0))
        assertFalse(MtGInfinityQueue.isValidTime(-1.0))
        assertFalse(MtGInfinityQueue.isValidTime(Double.NaN))
        assertTrue(MtGInfinityQueue.isValidWindow(0.0, 1.0))
        assertFalse(MtGInfinityQueue.isValidWindow(1.0, 1.0))
        assertFalse(MtGInfinityQueue.isValidWindow(0.0, Double.POSITIVE_INFINITY))
        assertTrue(q.summary(0.0, 8.0).contains("Mt/G/inf"))
    }

    // the comparison's rule for a time-dependent value

    private val window = TimeWindow(1.0, 8.0)
    private val value = AnalyticValue(15.0, ValueKind.EXACT_TIME_DEPENDENT, window = window)
    private fun est(avg: Double, sd: Double) = SimulationEstimate("L", avg, sd, 100)

    @Test
    fun aTimeDependentValueNeedsItsWindowAndOnlyItHasOne() {
        assertFailsWith<IllegalArgumentException> { AnalyticValue(15.0, ValueKind.EXACT_TIME_DEPENDENT) }
        assertFailsWith<IllegalArgumentException> { AnalyticValue(15.0, ValueKind.EXACT_STEADY_STATE, window = window) }
        assertFailsWith<IllegalArgumentException> { TimeWindow(2.0, 1.0) }
        assertFailsWith<IllegalArgumentException> { TimeWindow(-1.0, 1.0) }
        assertFailsWith<IllegalArgumentException>("a band it would ignore") {
            AnalyticValue(15.0, ValueKind.EXACT_TIME_DEPENDENT, band = 0.2, window = window)
        }
        assertFailsWith<IllegalArgumentException>("a relaxation time it would ignore") {
            AnalyticValue(15.0, ValueKind.EXACT_TIME_DEPENDENT, relaxationTime = 2.0, window = window)
        }
    }

    @Test
    fun aRunThatDoesNotMeasureTheWindowIsRefused() {
        val matching = RunContext(8.0, 1.0)
        val wrongWarmUp = RunContext(8.0, 0.0)
        val wrongLength = RunContext(10.0, 1.0)
        assertTrue(value.isMeasuredBy(matching))
        assertFalse(value.isMeasuredBy(wrongWarmUp))
        assertFalse(value.isMeasuredBy(wrongLength))
        assertTrue(AnalyticValue(1.0, ValueKind.EXACT_STEADY_STATE).isMeasuredBy(wrongWarmUp), "no window to measure")
        assertFailsWith<IllegalArgumentException> { AnalyticComparison.compare(est(15.0, 1.0), value, wrongWarmUp) }
        assertFailsWith<IllegalArgumentException> { AnalyticComparison.compare(est(15.0, 1.0), value, wrongLength) }
        assertEquals(Verdict.AGREES, AnalyticComparison.compare(est(15.0, 1.0), value, matching).verdict)
    }

    @Test
    fun aKnownPartOfTheRunIsCheckedWhenTheOtherIsUnknown() {
        val lengthOnlyWrong = RunContext(lengthOfReplication = 24.0)
        val warmUpOnlyWrong = RunContext(warmUpLength = 3.0)
        val lengthOnlyRight = RunContext(lengthOfReplication = 8.0)
        val warmUpOnlyRight = RunContext(warmUpLength = 1.0)
        assertFalse(value.isMeasuredBy(lengthOnlyWrong), "a known length that is not the window's end")
        assertFalse(value.isMeasuredBy(warmUpOnlyWrong), "a known warm-up that is not the window's start")
        assertTrue(value.isMeasuredBy(lengthOnlyRight))
        assertTrue(value.isMeasuredBy(warmUpOnlyRight))
        assertFailsWith<IllegalArgumentException> { AnalyticComparison.compare(est(15.0, 1.0), value, lengthOnlyWrong) }
        assertFailsWith<IllegalArgumentException> { AnalyticComparison.compare(est(15.0, 1.0), value, warmUpOnlyWrong) }
        val partly = AnalyticComparison.compare(est(15.0, 1.0), value, lengthOnlyRight)
        assertEquals(Verdict.AGREES, partly.verdict, partly.summary())
        assertTrue(partly.notes.any { it.contains("window was not checked") }, partly.summary())
    }

    @Test
    fun anUnknownRunIsNotedAndNoWarmUpIsNotTransient() {
        val unknown = AnalyticComparison.compare(est(15.0, 1.0), value, RunContext())
        assertTrue(unknown.notes.any { it.contains("window was not checked") }, unknown.summary())
        assertTrue(unknown.notes.none { it.contains("transient") }, unknown.summary())
        val fromZero = AnalyticValue(15.0, ValueKind.EXACT_TIME_DEPENDENT, window = TimeWindow(0.0, 8.0))
        val result = AnalyticComparison.compare(est(15.0, 1.0), fromZero, RunContext(8.0, 0.0))
        assertEquals(Verdict.AGREES, result.verdict, result.summary())
        assertEquals(Verdict.DISAGREES, AnalyticComparison.compare(est(18.0, 1.0), fromZero, RunContext(8.0, 0.0)).verdict)
    }

    /** Arrivals from [rates]; each stays for a lognormal time; [number] is the number in the system. */
    private class Station(parent: ModelElement, rates: PiecewiseConstantRateFunction) : ModelElement(parent, "Station") {
        val number = TWResponse(this, "NumberInSystem")
        private val service = RandomVariable(this, LognormalRV(1.5, 2.0, 2))
        private val arrivals = NHPPPiecewiseRateFunctionEventGenerator(this, { arrive() }, rates, 1)

        private fun arrive() {
            number.value = number.value + 1.0
            schedule(this::depart, service)
        }

        private fun depart(event: KSLEvent<Nothing>) {
            number.value = number.value - 1.0
        }
    }

    @Test
    fun aSeededSimulationOverTheWindowAgreesAndAWrongValueDisagrees() {
        val model = Model("MtGInfinityCheck", autoCSVReports = false)
        val station = Station(model, day)
        model.numberOfReplications = 400
        model.lengthOfReplication = 8.0
        model.lengthOfReplicationWarmUp = 1.0
        model.simulate()
        val estimate = SimulationEstimate.of(station.number.acrossReplicationStatistic)
        val run = RunContext(model.lengthOfReplication, model.lengthOfReplicationWarmUp)
        val analytic = AnalyticValue.timeAverageOf(MtGInfinityQueue(day, Lognormal(1.5, 2.0)), 1.0, 8.0)
        val result = AnalyticComparison.compare(estimate, analytic, run)
        assertEquals(Verdict.AGREES, result.verdict, result.summary())
        val wrong = AnalyticComparison.compare(estimate, analytic.copy(value = analytic.value * 1.2), run)
        assertEquals(Verdict.DISAGREES, wrong.verdict, wrong.summary())
    }
}

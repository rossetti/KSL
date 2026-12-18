package ksl.utilities.queueing

import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The station models against independent oracles: Little's law in every result, independent
 * closed forms and direct sums, values worked by hand, reductions of one model to another,
 * limits, large inputs, and the conditions with their checks.
 */
class QueueingCalculatorTest {

    private fun close(expected: Double, actual: Double, rel: Double = 1e-9, what: String = "") =
        assertTrue(abs(expected - actual) <= rel * max(1.0, abs(expected)), "$what expected $expected, was $actual")

    private fun factorial(n: Int): Double = (1..n).fold(1.0) { f, i -> f * i }

    /** A grid of every model at several loads. */
    private fun grid(): List<QueueingStationIfc> = buildList {
        for (rho in listOf(0.1, 0.5, 0.8, 0.95)) {
            add(MM1Queue(1.0, rho))
            for (c in listOf(1, 2, 5)) {
                add(MMcQueue(2.0, rho * c / 2.0, c))
                add(AllenCunneenGGcQueue(2.0, rho * c / 2.0, c, 0.5, 2.0))
                add(WhittGGcQueue(2.0, rho * c / 2.0, c, 2.0, 0.5))
            }
            add(MG1Queue(1.0, rho, 0.3))
            add(KingmanGG1Queue(1.0, rho, 0.7, 1.4))
        }
        for (a in listOf(0.5, 2.0, 7.0)) {
            add(MMcKQueue(a, 1.0, 2, 6))
            add(MMcKQueue(a, 1.0, 3, 3))
            add(ErlangLossQueue(a, 1.0, 4))
            add(MGInfinityQueue(a, 1.0))
            add(FiniteSourceQueue(a / 5.0, 1.0, 2, 8))
        }
    }

    /**
     * Little's law and the busy-server identity in every result. Most models derive one side from
     * the other, so these catch a wiring slip rather than a wrong derivation; L = Lq + B is
     * independent for the chain models. The independent checks are in the tests below.
     */
    @Test
    fun littlesLawAndTheBusyIdentityHoldInEveryResult() {
        for (q in grid()) {
            val le = q.effectiveArrivalRate
            close(q.expectedNumberInSystem, le * q.expectedTimeInSystem, what = "$q L")
            close(q.expectedNumberInQueue, le * q.expectedWaitInQueue, what = "$q Lq")
            close(q.expectedNumberInSystem, q.expectedNumberInQueue + q.expectedNumberBusy, what = "$q L = Lq + B")
            close(q.expectedNumberBusy, le * q.meanServiceTime, what = "$q B")
            q.utilization?.let { close(it, q.expectedNumberBusy / q.numServers!!, what = "$q rho") }
        }
    }

    @Test
    fun stateProbabilitiesSumToOneAndGiveL() {
        for (q in grid().filterIsInstance<StateProbabilitiesIfc>()) {
            q as QueueingStationIfc
            var total = 0.0
            var l = 0.0
            var busy = 0.0
            val c = q.numServers ?: Int.MAX_VALUE
            for (n in 0..20_000) {
                val p = q.probabilityOfN(n)
                total += p
                l += n * p
                busy += minOf(n, c) * p
            }
            close(1.0, total, 1e-9, "$q total")
            close(q.expectedNumberInSystem, l, 1e-8, "$q L")
            // the number busy from the state distribution, against B from the flow balance
            close(q.expectedNumberBusy, busy, 1e-8, "$q B")
            assertEquals(0.0, q.probabilityOfN(-1))
        }
    }

    @Test
    fun mm2WorkedByHand() {
        // lambda = 1, E(S) = 1, c = 2: P0 = 1/3, Lq = 1/3, L = 4/3, P(wait) = 1/3
        val q = MMcQueue(1.0, 1.0, 2)
        close(1.0 / 3.0, q.probabilityOfN(0))
        close(1.0 / 3.0, q.probabilityOfN(1))
        close(1.0 / 3.0, q.expectedNumberInQueue)
        close(4.0 / 3.0, q.expectedNumberInSystem)
        close(4.0 / 3.0, q.expectedTimeInSystem)
        close(1.0 / 3.0, q.probabilityOfWaiting)
        close(0.5, q.utilization)
    }

    @Test
    fun erlangBWorkedByHandAndByDirectSum() {
        close(0.5, ErlangFunctions.erlangB(1, 1.0))
        close(0.2, ErlangFunctions.erlangB(2, 1.0))
        close(4.0 / 19.0, ErlangFunctions.erlangB(3, 2.0))
        for (c in 1..12) for (a in listOf(0.3, 1.0, 4.5, 11.0)) {
            val direct = (a.pow(c) / factorial(c)) / (0..c).sumOf { a.pow(it) / factorial(it) }
            close(direct, ErlangFunctions.erlangB(c, a), 1e-12, "B($c, $a)")
        }
    }

    @Test
    fun erlangCAgreesWithTheChainOfALargeCapacity() {
        for (c in 1..6) for (rho in listOf(0.2, 0.6, 0.9)) {
            val a = rho * c
            val chain = MMcKQueue(a, 1.0, c, 2_000)
            val pWait = (c..2_000).sumOf { chain.probabilityOfN(it) }
            close(pWait, ErlangFunctions.erlangC(c, a), 1e-9, "C($c, $a)")
            close(MMcQueue(a, 1.0, c).probabilityOfWaiting, ErlangFunctions.erlangC(c, a), 1e-12)
        }
    }

    @Test
    fun mmcClosedFormLq() {
        for (c in 1..6) for (rho in listOf(0.2, 0.6, 0.9)) {
            val a = rho * c
            val p0 = 1.0 / ((0 until c).sumOf { a.pow(it) / factorial(it) } + a.pow(c) / (factorial(c) * (1.0 - rho)))
            val lq = p0 * a.pow(c) * rho / (factorial(c) * (1.0 - rho).pow(2))
            val q = MMcQueue(a, 1.0, c)
            close(lq, q.expectedNumberInQueue, 1e-10, "Lq c=$c rho=$rho")
            close(p0, q.probabilityOfN(0), 1e-10, "P0 c=$c rho=$rho")
        }
    }

    @Test
    fun mmcKClosedForms() {
        // M/M/1/K: L = rho/(1 - rho) - (K + 1) rho^(K+1)/(1 - rho^(K+1))
        for (rho in listOf(0.3, 0.9, 1.5)) for (k in listOf(1, 4, 10)) {
            val l = rho / (1 - rho) - (k + 1) * rho.pow(k + 1) / (1 - rho.pow(k + 1))
            close(l, MMcKQueue(rho, 1.0, 1, k).expectedNumberInSystem, 1e-10, "M/M/1/$k rho=$rho")
        }
        // M/M/c/K (Gross and Harris): Lq = P0 r^c rho/(c!(1 - rho)^2) [1 - rho^(K-c+1) - (1 - rho)(K - c + 1) rho^(K-c)]
        for (c in 2..4) for (k in listOf(c, c + 3, c + 10)) for (rho in listOf(0.4, 0.95, 1.3)) {
            val r = rho * c
            val p0 = 1.0 / ((0 until c).sumOf { r.pow(it) / factorial(it) } +
                r.pow(c) / factorial(c) * (1 - rho.pow(k - c + 1)) / (1 - rho))
            val lq = p0 * r.pow(c) * rho / (factorial(c) * (1 - rho).pow(2)) *
                (1 - rho.pow(k - c + 1) - (1 - rho) * (k - c + 1) * rho.pow(k - c))
            val q = MMcKQueue(r, 1.0, c, k)
            close(lq, q.expectedNumberInQueue, 1e-9, "Lq M/M/$c/$k rho=$rho")
            close(p0, q.probabilityOfN(0), 1e-9, "P0 M/M/$c/$k rho=$rho")
        }
    }

    @Test
    fun theChainAgreesWithADirectSumInBigDecimal() {
        val mc = MathContext.DECIMAL128
        for (c in 1..4) for (k in c..c + 6) for (a in listOf(0.5, 3.0, 9.0)) {
            // terms: a^n/n! below c, a^c/c! (a/c)^(n-c) from c
            val terms = (0..k).map { n ->
                var t = BigDecimal.ONE
                for (i in 1..n) t = t.multiply(BigDecimal(a)).divide(BigDecimal(minOf(i, c)), mc)
                t
            }
            val total = terms.fold(BigDecimal.ZERO) { s, t -> s.add(t) }
            val q = MMcKQueue(a, 1.0, c, k)
            for (n in 0..k) close(terms[n].divide(total, mc).toDouble(), q.probabilityOfN(n), 1e-12, "P$n M/M/$c/$k a=$a")
        }
    }

    @Test
    fun reductions() {
        for (rho in listOf(0.2, 0.7, 0.95)) {
            val mm1 = MM1Queue(1.0, rho)
            for (q in listOf<QueueingStationIfc>(
                MMcQueue(1.0, rho, 1), MG1Queue(1.0, rho, 1.0), KingmanGG1Queue(1.0, rho, 1.0, 1.0)
            )) {
                for (m in listOf(QueueingMeasure.NUMBER_IN_QUEUE, QueueingMeasure.TIME_IN_SYSTEM)) {
                    close(mm1.measure(m), q.measure(m), 1e-12, "$q $m")
                }
            }
            // M/D/1
            close(rho * rho / (2 * (1 - rho)), MG1Queue(1.0, rho, 0.0).expectedNumberInQueue, 1e-12)
            for (c in listOf(2, 4)) {
                val mmc = MMcQueue(1.0, rho * c, c)
                close(mmc.expectedWaitInQueue, AllenCunneenGGcQueue(1.0, rho * c, c).expectedWaitInQueue, 1e-12)
                close(mmc.expectedWaitInQueue, WhittGGcQueue(1.0, rho * c, c).expectedWaitInQueue, 1e-12)
            }
        }
        // the Erlang loss station is the M/M/c/c chain
        val loss = ErlangLossQueue(3.0, 1.0, 4)
        val chain = MMcKQueue(3.0, 1.0, 4, 4)
        close(chain.probabilityOfLoss, loss.probabilityOfLoss, 1e-12)
        close(chain.expectedNumberInSystem, loss.expectedNumberInSystem, 1e-12)
    }

    @Test
    fun limits() {
        // M/M/c/K tends to M/M/c as K grows
        val mmc = MMcQueue(1.6, 1.0, 2)
        close(mmc.expectedNumberInSystem, MMcKQueue(1.6, 1.0, 2, 500).expectedNumberInSystem, 1e-9)
        // M/M/c/K is continuous through a utilization of 1
        val below = MMcKQueue(2.0 - 1e-7, 1.0, 2, 10).expectedNumberInSystem
        val at = MMcKQueue(2.0, 1.0, 2, 10).expectedNumberInSystem
        val above = MMcKQueue(2.0 + 1e-7, 1.0, 2, 10).expectedNumberInSystem
        close(at, below, 1e-6)
        close(at, above, 1e-6)
        // a large finite source with N lambda fixed tends to M/M/c
        val total = 1.4
        val gaps = listOf(50, 500, 5_000).map { n ->
            val fs = FiniteSourceQueue(total / n, 1.0, 2, n)
            n to abs(fs.expectedNumberInSystem - MMcQueue(total, 1.0, 2).expectedNumberInSystem)
        }
        for ((n, gap) in gaps) assertTrue(gap < 40.0 / n, "N = $n gap $gap")
        // for large N the gap shrinks as 1/N: ten times the sources, about a tenth of the gap
        assertTrue(gaps[0].second > gaps[1].second)
        val ratio = gaps[1].second / gaps[2].second
        assertTrue(ratio > 9.0 && ratio < 11.0, "ratio $ratio")
    }

    @Test
    fun finiteSourceWaitingFromTheArrivalPointDistribution() {
        // arrivals see state n with probability proportional to (N - n) P(n)
        val n = 6
        val c = 2
        val lambda = 0.4
        val es = 1.5
        val t = DoubleArray(n + 1)
        t[0] = 1.0
        for (k in 1..n) t[k] = t[k - 1] * (n - k + 1) * lambda * es / minOf(k, c)
        val seen = (0..n).map { (n - it) * t[it] }
        val pWait = (c..n).sumOf { seen[it] } / seen.sum()
        val q = FiniteSourceQueue(lambda, es, c, n)
        close(pWait, q.probabilityOfWaiting, 1e-12)
        close(n * lambda * es / (1 + lambda * es), q.offeredLoad, 1e-12)
        // more servers than sources behave as one per source
        close(FiniteSourceQueue(lambda, es, n, n).expectedNumberInSystem, FiniteSourceQueue(lambda, es, n + 3, n).expectedNumberInSystem, 1e-12)
    }

    @Test
    fun largeInputsComputeWithoutOverflow() {
        val qs = listOf<QueueingStationIfc>(
            MMcQueue(990.0, 1.0, 1000), MMcKQueue(990.0, 1.0, 1000, 10_000), MMcKQueue(1200.0, 1.0, 1000, 10_000),
            ErlangLossQueue(950.0, 1.0, 1000), FiniteSourceQueue(0.5, 1.0, 1000, 5_000), MGInfinityQueue(5000.0, 1.0)
        )
        for (q in qs) for ((m, v) in q.measures()) assertTrue(v.isFinite() && v >= 0.0, "$q $m = $v")
        close(5000.0, MGInfinityQueue(5000.0, 1.0).expectedNumberInSystem)
        assertTrue(MGInfinityQueue(5000.0, 1.0).probabilityOfN(5000).isFinite())
    }

    @Test
    fun conditionsAndTheirChecks() {
        assertTrue(MM1Queue.isStable(0.99, 1.0))
        assertFalse(MM1Queue.isStable(1.0, 1.0))
        assertTrue(MMcQueue.isStable(1.99, 1.0, 2))
        assertFalse(MMcQueue.isStable(2.0, 1.0, 2))
        assertFalse(MMcQueue.isStable(1.0, 1.0, 0))
        assertTrue(MMcKQueue.isValid(5.0, 1.0, 2, 2))
        assertFalse(MMcKQueue.isValid(5.0, 1.0, 2, 1))
        assertTrue(MG1Queue.isStable(0.5, 1.0, 0.0))
        assertFalse(MG1Queue.isStable(0.5, 1.0, -0.1))
        assertTrue(GGApproximation.isStable(1.0, 1.0, 2, 0.0, 0.0))
        assertFalse(GGApproximation.isStable(2.0, 1.0, 2, 1.0, 1.0))
        assertFalse(ErlangFunctions.isErlangCDefined(2, 2.0))
        assertTrue(ErlangFunctions.isErlangCDefined(2, 1.99))
        // a check never throws
        assertFalse(MMcQueue.isStable(-1.0, Double.NaN, -3))
        // a refusal names the check
        val e = assertFailsWith<IllegalArgumentException> { MMcQueue(2.0, 1.0, 2) }
        assertTrue(e.message!!.contains("MMcQueue.isStable"))
        assertTrue(assertFailsWith<IllegalArgumentException> { MMcKQueue(1.0, 1.0, 3, 2) }.message!!.contains("MMcKQueue.isValid"))
        assertTrue(assertFailsWith<IllegalArgumentException> { MM1Queue(1.0, 1.0) }.message!!.contains("MM1Queue.isStable"))
        assertTrue(assertFailsWith<IllegalArgumentException> { ErlangFunctions.erlangC(2, 3.0) }.message!!.contains("isErlangCDefined"))
    }

    @Test
    fun measuresAModelDoesNotGive() {
        val gg = WhittGGcQueue(1.0, 1.5, 2)
        assertFalse(gg.hasMeasure(QueueingMeasure.PROBABILITY_OF_WAITING))
        assertNull(gg.probabilityOfWaiting)
        val e = assertFailsWith<IllegalArgumentException> { gg.measure(QueueingMeasure.PROBABILITY_OF_WAITING) }
        assertTrue(e.message!!.contains("WAIT_IN_QUEUE"))
        assertEquals(ValueKind.APPROXIMATION, gg.kindOf(QueueingMeasure.WAIT_IN_QUEUE))
        assertEquals(ValueKind.EXACT_STEADY_STATE, gg.kindOf(QueueingMeasure.UTILIZATION))
        val inf = MGInfinityQueue(2.0, 3.0)
        assertNull(inf.numServers)
        assertNull(inf.utilization)
        assertFalse(inf.hasMeasure(QueueingMeasure.UTILIZATION))
        assertEquals(0.0, inf.expectedWaitInQueue)
        assertNull(MMcKQueue(1.0, 1.0, 1, 3).relaxationTime)
        // relaxation times
        close(1.0 / (1 - kotlin.math.sqrt(0.5)).pow(2), MM1Queue(0.5, 1.0).relaxationTime)
        close(MM1Queue(0.5, 1.0).relaxationTime, MMcQueue(0.5, 1.0, 1).relaxationTime)
        close(MM1Queue(0.5, 1.0).relaxationTime * 2.0, KingmanGG1Queue(0.5, 1.0, 2.0, 2.0).relaxationTime)
        assertTrue(MMcQueue(1.0, 1.0, 2).summary().contains("P(wait)"))
        assertTrue(MMcQueue(12.0, 0.1333, 2).toString().startsWith("MMcQueue(lambda=12.00, E(S)=0.1333, c=2"))
    }

    @Test
    fun fewestServers() {
        for (load in listOf(0.5, 2.0, 2.5, 9.7, 40.0)) for (p in listOf(0.05, 0.2, 0.5)) {
            val c = ErlangFunctions.minServers(load, p)
            assertTrue(ErlangFunctions.erlangC(c, load) <= p, "load $load p $p c $c")
            if (c - 1 > load) assertTrue(ErlangFunctions.erlangC(c - 1, load) > p)
            assertTrue(abs(ErlangFunctions.squareRootStaffing(load, p) - c) <= 2, "load $load p $p")
        }
        // a non-integer load can be served by the next integer above it
        assertEquals(3, ErlangFunctions.minServers(2.5, 0.99))
    }
}

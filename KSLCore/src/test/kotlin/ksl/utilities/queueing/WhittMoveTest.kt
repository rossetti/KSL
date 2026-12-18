package ksl.utilities.queueing

import ksl.utilities.misc.GGcWhittApproximation
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The G/G/c approximation moved from `ksl.utilities.misc` gives the same values in its new home,
 * and the class left behind delegates to it.
 */
@Suppress("DEPRECATION")
class WhittMoveTest {

    /** The expected wait in queue as the class computed it before the move, kept here as the oracle. */
    private fun frozenWaitInQ(mtba: Double, meanST: Double, m: Int, scva: Double, scvs: Double): Double {
        val rho = meanST / (mtba * m)
        fun erlangB(c: Int, a: Double): Double {
            var b = 1.0
            for (i in 1..c) { val t = a * b; b = t / (i + t) }
            return b
        }
        fun erlangC(c: Int, a: Double): Double { val b = erlangB(c, a); return c * b / (c - a * (1.0 - b)) }
        fun gamma(): Double = min(0.24, (1.0 - rho) * (m - 1.0) * (sqrt(4.0 + 5.0 * m) - 2.0) / (16.0 * m * rho))
        fun phiOne() = 1.0 + gamma()
        fun phiThree() = (1.0 - 4.0 * gamma()) * exp(-2.0 * (1.0 - rho) / (3.0 * rho))
        fun phiFour() = min(1.0, (phiOne() + phiThree()) / 2.0)
        fun psi(scv: Double) = if (scv >= 1.0) 1.0 else phiFour().pow(2.0 * (1.0 - scv))
        val scv = (scva + scvs) / 2.0
        val phi = when {
            scva == scvs -> psi(scva)
            scva > scvs -> { val d = 4.0 * scva - 3.0 * scvs; 4.0 * (scva - scvs) / d * phiOne() + scvs / d * psi(scv) }
            scva == 0.0 -> phiThree()
            else -> { val d = 2.0 * (scva + scvs); (scvs - scva) / d * phiThree() + (scvs + 3.0 * scva) / d * psi(scv) }
        }
        val wqMMc = erlangC(m, m * rho) / ((1.0 - rho) * m)
        return meanST * phi * scv * wqMMc
    }

    private fun close(expected: Double, actual: Double) =
        assertTrue(abs(expected - actual) <= 1e-12 * max(1.0, abs(expected)), "expected $expected, was $actual")

    @Test
    fun theMovedApproximationGivesTheOldValues() {
        for (m in listOf(1, 2, 3, 5, 10)) for (rho in listOf(0.2, 0.5, 0.8, 0.95)) {
            for (scva in listOf(0.0, 0.25, 1.0, 2.0)) for (scvs in listOf(0.0, 0.5, 1.0, 3.0)) {
                val mtba = 1.0
                val meanST = rho * m * mtba
                val expected = frozenWaitInQ(mtba, meanST, m, scva, scvs)
                val moved = WhittGGcQueue(1.0 / mtba, meanST, m, scva, scvs)
                close(expected, moved.expectedWaitInQueue)
                val old = GGcWhittApproximation(mtba, meanST, m, scva, scvs)
                close(expected, old.waitInQ)
                close(moved.expectedNumberInQueue, old.numInQ)
                close(moved.expectedNumberInSystem, old.numInSys)
                close(moved.expectedTimeInSystem, old.systemTime)
                close(moved.expectedNumberBusy, old.numInService)
                close(moved.utilization, old.rho)
            }
        }
    }

    @Test
    fun theOldErlangCRefusesALoadAtOrAboveTheServers() {
        // a load of 3 on 2 servers has no steady state; the old function returned 1.8, which is no probability
        assertFailsWith<IllegalArgumentException> { GGcWhittApproximation.erlangC(2, 3.0) }
        assertEquals(ErlangFunctions.erlangC(2, 1.5), GGcWhittApproximation.erlangC(2, 1.5))
    }
}

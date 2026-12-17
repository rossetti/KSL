/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.modeling.nhpp

import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  Arrivals of a nonhomogeneous Poisson process that cross the end of its rate pattern: a repeating
 *  pattern continues into the next cycle where the unit-rate process left off, and a pattern followed by
 *  a last rate continues at that rate from the end of the pattern.
 */
class NHPPTimeBtwEventRVTest {

    /** Records the time of every arrival of a piecewise rate function generator. */
    private class Arrivals(
        parent: ModelElement,
        rateFunction: PiecewiseRateFunction,
        lastRate: Double = Double.NaN
    ) : ModelElement(parent, "Arrivals") {
        val times = mutableListOf<Double>()
        val perReplication = mutableListOf<List<Double>>()
        val generator = NHPPPiecewiseRateFunctionEventGenerator(
            this, { times.add(time) }, rateFunction, STREAM, lastRate, name = "Gen"
        )

        override fun initialize() {
            times.clear()
        }

        override fun replicationEnded() {
            perReplication.add(times.toList())
        }
    }

    /** The unit exponential draws of the model's stream, replication by replication. */
    private fun unitDraws(m: Model, replication: Int, count: Int): List<Double> {
        val stream = m.streamProvider.rnStream(STREAM)
        stream.resetStartStream()
        repeat(replication - 1) { stream.advanceToNextSubStream() }
        return List(count) { -ln(1.0 - stream.randU01()) }
    }

    @Test
    fun aSparseRepeatingPatternKeepsItsCountPerCycle() {
        // rates 0.1 and 0.2 over two intervals of 10: 3 arrivals expected per cycle of 20
        val m = Model("SparseCycle", autoCSVReports = false)
        val f = PiecewiseConstantRateFunction(doubleArrayOf(10.0, 10.0), doubleArrayOf(0.1, 0.2))
        val a = Arrivals(m, f)
        m.numberOfReplications = 1
        m.lengthOfReplication = 20.0 * CYCLES
        m.simulate()
        val times = a.perReplication.single()
        val perCycle = times.size.toDouble() / CYCLES
        // 30,000 expected arrivals: the standard error of the count per cycle is about 0.017
        assertEquals(3.0, perCycle, 0.07, "mean arrivals per cycle")
        val atCycleStarts = times.count { it % 20.0 == 0.0 }
        assertEquals(0, atCycleStarts, "arrivals placed exactly at a cycle start")
    }

    @Test
    fun aRepeatingUnitRateIsAPoissonProcessOnTheSameDraws() {
        // one segment of rate 1 over [0, 1]: each cycle's total is 1, so a gap often overshoots
        // more than half a cycle, and the arrival times are the running sums of the unit draws
        val m = Model("UnitCycle", autoCSVReports = false)
        val f = PiecewiseConstantRateFunction(doubleArrayOf(1.0), doubleArrayOf(1.0))
        val a = Arrivals(m, f)
        m.numberOfReplications = 1
        m.lengthOfReplication = 200.0
        m.simulate()
        val times = a.perReplication.single()
        val draws = unitDraws(m, 1, times.size)
        var expected = 0.0
        for ((i, t) in times.withIndex()) {
            expected += draws[i]
            assertTrue(abs(expected - t) < 1e-9, "arrival $i at $t, expected $expected")
        }
        assertTrue(times.size > 150, "a rate-1 process over 200 time units")
    }

    @Test
    fun aLastRateContinuesFromTheEndOfThePattern() {
        // rate 1 over [0, 1], then rate 1 for ever: the same Poisson process as above, in every
        // replication, including those whose first crossing overshoots the pattern by more than half
        val m = Model("LastRate", autoCSVReports = false)
        val f = PiecewiseConstantRateFunction(doubleArrayOf(1.0), doubleArrayOf(1.0))
        val a = Arrivals(m, f, lastRate = 1.0)
        m.numberOfReplications = 40
        m.lengthOfReplication = 6.0
        m.simulate()
        var bigOvershoots = 0
        for ((r, times) in a.perReplication.withIndex()) {
            val draws = unitDraws(m, r + 1, times.size + 1)
            var expected = 0.0
            var crossed = false
            for ((i, t) in times.withIndex()) {
                expected += draws[i]
                if (!crossed && expected >= 1.0) {
                    crossed = true
                    if (expected >= 1.5) bigOvershoots++
                }
                assertTrue(abs(expected - t) < 1e-9, "replication ${r + 1}, arrival $i at $t, expected $expected")
            }
        }
        assertTrue(bigOvershoots > 0, "at least one replication must overshoot the pattern by more than half")
    }

    companion object {
        private const val STREAM = 3
        private const val CYCLES = 10_000
    }
}

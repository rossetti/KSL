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

import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.statistic.Statistic
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  A nonhomogeneous arrival process scaled for one replication by `rateMultiplier`, and a generator that
 *  is suspended and resumed, or turned on late, continuing from the current time.
 */
class NHPPRateMultiplierTest {

    /** Arrivals from a piecewise rate function; [multiplierFor] gives each replication's multiplier. */
    private class Arrivals(
        parent: ModelElement,
        rateFunction: PiecewiseRateFunction,
        private val multiplierFor: (Int) -> Double? = { null },
        startOnInitialize: Boolean = true
    ) : ModelElement(parent, "Arrivals") {
        val times = mutableListOf<Double>()
        val counts = Statistic("counts")
        val perReplication = mutableListOf<List<Double>>()
        val generator = NHPPPiecewiseRateFunctionEventGenerator(
            this, { times.add(time) }, rateFunction, STREAM, name = "Gen"
        ).also { it.startOnInitializeOption = startOnInitialize }

        // runs after the generator's own initialize(), which has already scheduled the first arrival
        override fun initialize() {
            times.clear()
            multiplierFor(model.currentReplicationNumber)?.let { generator.rateMultiplier = it }
        }

        override fun replicationEnded() {
            counts.collect(times.size.toDouble())
            perReplication.add(times.toList())
        }
    }

    private fun unitDraws(m: Model, replication: Int, count: Int): List<Double> {
        val stream = m.streamProvider.rnStream(STREAM)
        stream.resetStartStream()
        repeat(replication - 1) { stream.advanceToNextSubStream() }
        return List(count) { -ln(1.0 - stream.randU01()) }
    }

    @Test
    fun aMultiplierScalesItsReplicationOnly() {
        val m = Model("Scaled", autoCSVReports = false)
        val f = PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(1.0))
        val a = Arrivals(m, f, multiplierFor = { r -> if (r % 2 == 1) 2.0 else null })
        m.numberOfReplications = 200
        m.lengthOfReplication = 100.0
        m.simulate()
        val scaled = Statistic(a.perReplication.filterIndexed { i, _ -> i % 2 == 0 }.map { it.size.toDouble() }.toDoubleArray())
        val base = Statistic(a.perReplication.filterIndexed { i, _ -> i % 2 == 1 }.map { it.size.toDouble() }.toDoubleArray())
        // 100 replications each: standard errors of about 1.4 and 1.0
        assertEquals(200.0, scaled.average, 6.0, "replications with a multiplier of 2")
        assertEquals(100.0, base.average, 4.0, "replications without a multiplier")
    }

    @Test
    fun aMultiplierSetInInitializeScalesTheFirstArrivalToo() {
        // rate 1 scaled by 2.5: arrival times are the running sums of the unit draws divided by 2.5,
        // as in a hand-written generator of the day's Poisson process
        val m = Model("FirstArrival", autoCSVReports = false)
        val f = PiecewiseConstantRateFunction(doubleArrayOf(1.0), doubleArrayOf(1.0))
        val a = Arrivals(m, f, multiplierFor = { 2.5 })
        m.numberOfReplications = 3
        m.lengthOfReplication = 40.0
        m.simulate()
        for ((r, times) in a.perReplication.withIndex()) {
            val draws = unitDraws(m, r + 1, times.size)
            var expected = 0.0
            for ((i, t) in times.withIndex()) {
                expected += draws[i] / 2.5
                assertTrue(abs(expected - t) < 1e-9, "replication ${r + 1}, arrival $i at $t, expected $expected")
            }
            assertTrue(times.size > 60, "a rate of 2.5 over 40 time units")
        }
    }

    @Test
    fun aScaledRepeatingPatternKeepsItsScaledCountPerCycle() {
        // rates 0.1 and 0.2 over two intervals of 10, doubled: 6 arrivals expected per cycle of 20
        val m = Model("ScaledCycle", autoCSVReports = false)
        val f = PiecewiseConstantRateFunction(doubleArrayOf(10.0, 10.0), doubleArrayOf(0.1, 0.2))
        val a = Arrivals(m, f, multiplierFor = { 2.0 })
        val cycles = 5_000
        m.numberOfReplications = 1
        m.lengthOfReplication = 20.0 * cycles
        m.simulate()
        // 30,000 expected arrivals: the standard error of the count per cycle is about 0.035
        assertEquals(6.0, a.times.size.toDouble() / cycles, 0.14)
    }

    @Test
    fun aMultiplierMustBePositiveAndSetDuringTheRun() {
        val m = Model("Misuse", autoCSVReports = false)
        val f = PiecewiseConstantRateFunction(doubleArrayOf(1.0), doubleArrayOf(1.0))
        val a = Arrivals(m, f)
        assertThrows<IllegalArgumentException> { a.generator.rateMultiplier = 2.0 }
        for (bad in listOf(0.0, -1.0, Double.POSITIVE_INFINITY, Double.NaN)) {
            val m2 = Model("Bad", autoCSVReports = false)
            Arrivals(m2, f, multiplierFor = { bad })
            m2.numberOfReplications = 1
            m2.lengthOfReplication = 1.0
            assertThrows<IllegalArgumentException> { m2.simulate() }
        }
    }

    /** No arrivals before 50, then rate 5 until 100. */
    private fun lateRates() = PiecewiseConstantRateFunction(doubleArrayOf(50.0, 50.0), doubleArrayOf(0.0, 5.0))

    @Test
    fun aResumedGeneratorRunsFromTheTimeItResumes() {
        val m = Model("Resume", autoCSVReports = false)
        val a = Arrivals(m, lateRates())
        object : ModelElement(m, "Switch") {
            override fun initialize() {
                schedule({ _: KSLEvent<Nothing> -> a.generator.suspend() }, 10.0)
                schedule({ _: KSLEvent<Nothing> -> a.generator.resume() }, 60.0)
            }
        }
        m.numberOfReplications = 20
        m.lengthOfReplication = 100.0
        m.simulate()
        for (times in a.perReplication) {
            assertTrue(times.all { it >= 60.0 }, "arrivals before the resume: ${times.filter { it < 60.0 }}")
        }
        // 40 time units at rate 5
        assertEquals(200.0, a.counts.average, 7.0)
    }

    /**
     *  Rate 1 until 8, none from 8 to 10, then the last rate of 1000. The last arrival before 8 draws a
     *  gap that crosses the end of the pattern, so the process is already on its last rate when the
     *  generator is suspended at 9; resumed at 9.5, it must still follow the pattern, with no arrival
     *  before 10.
     */
    @Test
    fun aGeneratorResumedBeforeTheLastRateFollowsThePattern() {
        val m = Model("ResumeBeforeLastRate", autoCSVReports = false)
        val times = mutableListOf<Double>()
        val early = mutableListOf<Double>()
        val gen = NHPPEventGenerator(
            m, { _ -> times.add(m.time) },
            PiecewiseConstantRateFunction(doubleArrayOf(8.0, 2.0), doubleArrayOf(1.0, 0.0)),
            STREAM, lastRate = 1000.0, name = "Gen"
        )
        object : ModelElement(m, "Switch") {
            override fun initialize() {
                times.clear()
                schedule({ _: KSLEvent<Nothing> -> gen.suspend() }, 9.0)
                schedule({ _: KSLEvent<Nothing> -> gen.resume() }, 9.5)
            }

            override fun replicationEnded() {
                early.addAll(times.filter { it > 8.0 && it < 10.0 })
            }
        }
        m.numberOfReplications = 20
        m.lengthOfReplication = 11.0
        m.simulate()
        assertTrue(early.isEmpty(), "arrivals where the rate is 0: $early")
    }

    /** The arrivals in each of 500 replications at a constant [rate], after [setUp] acts on the generator in `initialize()`. */
    private fun arrivalCounts(
        rate: Double, length: Double, endingTime: Double = Double.POSITIVE_INFINITY,
        setUp: (NHPPPiecewiseRateFunctionEventGenerator) -> Unit
    ): List<Int> {
        val m = Model("Counts", autoCSVReports = false)
        val a = Arrivals(m, PiecewiseConstantRateFunction(doubleArrayOf(8.0), doubleArrayOf(rate)))
        a.generator.initialEndingTime = endingTime
        object : ModelElement(m, "SetUp") {
            override fun initialize() {
                setUp(a.generator)
            }
        }
        m.numberOfReplications = 500
        m.lengthOfReplication = length
        m.simulate()
        return a.perReplication.map { it.size }
    }

    @Test
    fun aRaisedMultiplierBringsBackAFirstArrivalPastTheEndOfTheReplication() {
        // at rate 0.1 the first gap often runs past 8; raised tenfold, the arrivals are those of rate 1
        val expected = arrivalCounts(1.0, 8.0) {}
        assertEquals(expected, arrivalCounts(0.1, 8.0) { it.rateMultiplier = 10.0 })
    }

    @Test
    fun aRaisedMultiplierBringsBackAFirstArrivalPastTheEndingTime() {
        val expected = arrivalCounts(1.0, 20.0, endingTime = 8.0) {}
        assertEquals(expected, arrivalCounts(0.1, 20.0, endingTime = 8.0) { it.rateMultiplier = 10.0 })
        // raised and set back, the arrivals are those of the rate function alone
        assertEquals(
            arrivalCounts(0.1, 20.0, endingTime = 8.0) {},
            arrivalCounts(0.1, 20.0, endingTime = 8.0) { it.rateMultiplier = 10.0; it.rateMultiplier = 1.0 }
        )
    }

    @Test
    fun aGeneratorTurnedOffOrSuspendedStaysSoWhenTheMultiplierChanges() {
        val none = List(500) { 0 }
        assertEquals(none, arrivalCounts(0.1, 20.0, endingTime = 8.0) { it.turnOffGenerator(); it.rateMultiplier = 10.0 })
        assertEquals(none, arrivalCounts(0.1, 20.0) { it.suspend(); it.rateMultiplier = 10.0 })
    }

    @Test
    fun aGeneratorTurnedOnLateRunsFromItsFirstEvent() {
        val m = Model("TurnOn", autoCSVReports = false)
        val a = Arrivals(m, lateRates(), startOnInitialize = false)
        object : ModelElement(m, "Switch") {
            override fun initialize() {
                schedule({ _: KSLEvent<Nothing> -> a.generator.turnOnGenerator(1.0) }, 69.0)
            }
        }
        m.numberOfReplications = 20
        m.lengthOfReplication = 100.0
        m.simulate()
        for (times in a.perReplication) {
            assertEquals(70.0, times.first())
            assertTrue(times.zipWithNext().all { (x, y) -> y > x })
        }
        // the first event at 70, then 30 time units at rate 5
        assertEquals(151.0, a.counts.average, 6.0)
    }

    companion object {
        private const val STREAM = 3
    }

    /** The arrival times of each replication at a constant [rate], ending at 10, with [changes] at their times. */
    private fun endingAtTen(
        rate: Double, vararg changes: Pair<Double, (NHPPPiecewiseRateFunctionEventGenerator) -> Unit>
    ): List<List<Double>> {
        val m = Model("Ending", autoCSVReports = false)
        val a = Arrivals(m, PiecewiseConstantRateFunction(doubleArrayOf(50.0), doubleArrayOf(rate)))
        a.generator.initialEndingTime = 10.0
        object : ModelElement(m, "Script") {
            override fun initialize() {
                for ((t, change) in changes) schedule({ _: KSLEvent<Nothing> -> change(a.generator) }, t)
            }
        }
        m.numberOfReplications = 4_000
        m.lengthOfReplication = 30.0
        m.simulate()
        return a.perReplication
    }

    @Test
    fun resumingRedrawsAGapThatRanPastTheEndingTime() {
        val runs = endingAtTen(0.1, 1.0 to { it.suspend() }, 2.0 to { it.resume() })
        // from 2 to 10 at rate 0.1 there is no arrival with probability exp(-0.8); standard error about 0.008
        val none = runs.count { times -> times.none { it > 2.0 } }.toDouble() / runs.size
        assertEquals(kotlin.math.exp(-0.8), none, 0.03)
    }

    @Test
    fun aChangedEndingTimeAppliesAtOnce() {
        val whole = endingAtTen(0.3, 0.0 to { it.endingTime = 20.0 })
        assertEquals(whole, endingAtTen(0.3, 5.0 to { it.endingTime = 20.0 }))
        assertEquals(6.0, whole.map { it.size }.average(), 0.2)
        assertEquals(
            whole.map { times -> times.filter { it <= 7.0 } },
            endingAtTen(0.3, 5.0 to { it.endingTime = 7.0 })
        )
    }
}

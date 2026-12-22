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
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.math.abs
import kotlin.math.ln
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A time-varying arrival process scaled in every replication by the generator's `rateScale` control. */
class NHPPRateScaleTest {

    private class Arrivals(
        parent: ModelElement,
        rateFunction: PiecewiseRateFunction,
        lastRate: Double = Double.NaN,
        private val multiplier: Double? = null
    ) : ModelElement(parent, "Arrivals") {
        val times = mutableListOf<Double>()
        val perReplication = mutableListOf<List<Double>>()
        val generator = NHPPEventGenerator(this, { times.add(time) }, rateFunction, STREAM, lastRate, name = "Gen")

        override fun initialize() {
            times.clear()
            multiplier?.let { generator.rateMultiplier = it }
        }

        override fun replicationEnded() {
            perReplication.add(times.toList())
        }
    }

    private fun unitDraws(m: Model, replication: Int, count: Int): List<Double> {
        val stream = m.streamProvider.rnStream(STREAM)
        stream.resetStartStream()
        repeat(replication - 1) { stream.advanceToNextSubStream() }
        return List(count) { -ln(1.0 - stream.randU01()) }
    }

    /** Checks that every replication's arrival times are the running sums of the unit draws divided by [rate]. */
    private fun assertArrivalsAtRate(m: Model, a: Arrivals, rate: Double) {
        for ((r, times) in a.perReplication.withIndex()) {
            val draws = unitDraws(m, r + 1, times.size)
            var expected = 0.0
            for ((i, t) in times.withIndex()) {
                expected += draws[i] / rate
                assertTrue(abs(expected - t) < 1e-9, "replication ${r + 1}, arrival $i at $t, expected $expected")
            }
            assertTrue(times.isNotEmpty())
        }
    }

    private fun unitRate() = PiecewiseConstantRateFunction(doubleArrayOf(1.0), doubleArrayOf(1.0))

    @Test
    @DisplayName("A scale set before the run scales every replication, and is kept after the run")
    fun aScaleScalesEveryReplication() {
        val m = Model("Scaled", autoCSVReports = false)
        val a = Arrivals(m, unitRate())
        a.generator.rateScale = 2.5
        m.numberOfReplications = 3
        m.lengthOfReplication = 20.0
        m.simulate()
        assertArrivalsAtRate(m, a, 2.5)
        assertEquals(2.5, a.generator.rateScale)
    }

    @Test
    @DisplayName("The scale and the per-replication multiplier combine as a product")
    fun scaleAndMultiplierCombine() {
        val m = Model("Combined", autoCSVReports = false)
        val a = Arrivals(m, unitRate(), multiplier = 1.5)
        a.generator.rateScale = 2.0
        m.numberOfReplications = 2
        m.lengthOfReplication = 20.0
        m.simulate()
        assertArrivalsAtRate(m, a, 3.0)
    }

    @Test
    @DisplayName("The scale is a numeric control a run configuration can set by the generator's name")
    fun theScaleIsAControl() {
        val m = Model("Control", autoCSVReports = false)
        val a = Arrivals(m, unitRate())
        assertEquals(1.0, m.controls().control("Gen.rateScale")!!.value)
        // as a run configuration applies it: staged, then set when the experiment is set up
        m.experimentalControls = mapOf("Gen.rateScale" to 4.0)
        m.numberOfReplications = 2
        m.lengthOfReplication = 10.0
        m.simulate()
        assertArrivalsAtRate(m, a, 4.0)
        assertEquals(4.0, a.generator.rateScale)
    }

    @Test
    @DisplayName("The last rate after the end of the pattern is scaled too")
    fun theLastRateIsScaled() {
        val m = Model("LastRate", autoCSVReports = false)
        val a = Arrivals(m, unitRate(), lastRate = 4.0)
        a.generator.rateScale = 2.0
        m.numberOfReplications = 1
        m.lengthOfReplication = 1001.0
        m.simulate()
        // 8000 arrivals expected after time 1: a standard deviation of about 90
        assertEquals(8000.0, a.times.count { it > 1.0 }.toDouble(), 400.0)
    }

    @Test
    @DisplayName("A scale that is not positive and finite, or set while the model runs, is refused, as the check predicts")
    fun misuseIsRefused() {
        val m = Model("Misuse", autoCSVReports = false)
        val a = Arrivals(m, unitRate())
        for (bad in listOf(0.0, -1.0, Double.POSITIVE_INFINITY, Double.NaN)) {
            assertFalse(a.generator.canSetRateScale(bad))
            assertThrows<IllegalArgumentException> { a.generator.rateScale = bad }
        }
        assertTrue(a.generator.canSetRateScale(Double.MIN_VALUE))
        var refused = false
        var predicted = true
        object : ModelElement(m, "Probe") {
            override fun initialize() {
                predicted = a.generator.canSetRateScale(2.0)
                refused = runCatching { a.generator.rateScale = 2.0 }.isFailure
            }
        }
        m.numberOfReplications = 1
        m.lengthOfReplication = 1.0
        m.simulate()
        assertFalse(predicted)
        assertTrue(refused)
        assertEquals(1.0, a.generator.rateScale)
    }

    @Test
    @DisplayName("A scaled repeating pattern keeps its scaled count per cycle")
    fun aScaledRepeatingPattern() {
        // rates 0.1 and 0.2 over two intervals of 10, scaled by 2: 6 arrivals expected per cycle of 20
        val m = Model("ScaledCycle", autoCSVReports = false)
        val a = Arrivals(m, PiecewiseConstantRateFunction(doubleArrayOf(10.0, 10.0), doubleArrayOf(0.1, 0.2)))
        a.generator.rateScale = 2.0
        val cycles = 5_000
        m.numberOfReplications = 1
        m.lengthOfReplication = 20.0 * cycles
        m.simulate()
        // 30,000 expected arrivals: the standard error of the count per cycle is about 0.035
        assertEquals(6.0, a.times.size.toDouble() / cycles, 0.14)
    }

    /**
     *  The second arrival's gap, on the last rate, with a scale of 2; with [switchTo], the multiplier changes to
     *  it at the instant of the first arrival, after the generator has drawn that gap.
     */
    private fun secondGap(switchTo: Double?): Double {
        val m = Model("Redraw", autoCSVReports = false)
        val times = mutableListOf<Double>()
        lateinit var gen: NHPPEventGenerator
        val switcher = object : ModelElement(m, "Switch") {
            fun switchNow() {
                if (switchTo != null) schedule({ _: ksl.simulation.KSLEvent<Nothing> -> gen.rateMultiplier = switchTo }, 0.0)
            }
        }
        // no arrivals over the pattern, then the last rate of 1
        gen = NHPPEventGenerator(m, { _ ->
            times.add(m.time)
            if (times.size == 1) switcher.switchNow()
        }, PiecewiseConstantRateFunction(doubleArrayOf(1.0), doubleArrayOf(0.0)), STREAM, lastRate = 1.0, name = "Gen")
        gen.rateScale = 2.0
        m.numberOfReplications = 1
        m.lengthOfReplication = 1000.0
        m.simulate()
        return times[1] - times[0]
    }

    @Test
    @DisplayName("A multiplier changed at the instant of a draw on the last rate redraws the gap for the scale times the new multiplier")
    fun aRedrawKeepsTheScale() {
        val unchanged = secondGap(null)
        val switched = secondGap(3.0)
        // drawn for a rate in force of 2, redrawn for 2 x 3
        assertEquals(unchanged / 3.0, switched, 1e-9 * unchanged)
    }

    private class Entities(parent: ModelElement) : ksl.modeling.entity.ProcessModel(parent, "Entities") {
        private inner class Thing : Entity() {
            val life: ksl.modeling.entity.KSLProcess = process(isDefaultProcess = true) { }
        }

        val arrivals: NHPPEventGenerator =
            NHPPEntityGenerator(::Thing, PiecewiseConstantRateFunction(doubleArrayOf(1.0), doubleArrayOf(1.0)), streamNum = 4, name = "EntityGen")
    }

    @Test
    @DisplayName("Each of the three time-varying generators has the scale as a control")
    fun everyGeneratorHasTheControl() {
        val m = Model("Generators", autoCSVReports = false)
        Arrivals(m, unitRate())
        NHPPPiecewiseRateFunctionEventGenerator(m, { }, unitRate(), 5, name = "PiecewiseGen")
        Entities(m)
        for (key in listOf("Gen.rateScale", "PiecewiseGen.rateScale", "EntityGen.rateScale")) {
            assertTrue(m.controls().hasControl(key), key)
        }
    }

    companion object {
        private const val STREAM = 3
    }
}

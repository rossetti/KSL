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

package ksl.modeling.entity

import ksl.modeling.nhpp.NHPPPiecewiseRateFunctionEventGenerator
import ksl.modeling.nhpp.NHPPPiecewiseRateFunctionTimeBtwEventRV
import ksl.modeling.nhpp.PiecewiseConstantRateFunction
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  A process model's entities arriving at a rate that varies over time, through
 *  `ProcessModel.NHPPEntityGenerator`.
 */
class NHPPEntityGeneratorTest {

    private fun rates() = PiecewiseConstantRateFunction(doubleArrayOf(10.0, 10.0), doubleArrayOf(0.5, 2.0))

    private enum class Form { RATE_FUNCTION, TIME_BTW_EVENTS, EVENT_GENERATOR_WORKAROUND }

    /** Records each entity's start time; arrivals come from the chosen form, all on stream 3. */
    private class Arrivals(
        parent: ModelElement,
        form: Form,
        maxNumber: Long = Long.MAX_VALUE,
        lastTime: Double = Double.POSITIVE_INFINITY,
        rateFunction: PiecewiseConstantRateFunction,
        private val withProcess: Boolean = true
    ) : ProcessModel(parent, "Arrivals") {
        val starts = mutableListOf<Double>()

        inner class Specimen : Entity() {
            val arrive = process(isDefaultProcess = withProcess) { starts.add(time) }
        }

        init {
            when (form) {
                Form.RATE_FUNCTION ->
                    NHPPEntityGenerator(::Specimen, rateFunction, streamNum = 3,
                        maxNumberOfEvents = maxNumber, timeOfTheLastEvent = lastTime)
                Form.TIME_BTW_EVENTS ->
                    NHPPEntityGenerator(::Specimen,
                        NHPPPiecewiseRateFunctionTimeBtwEventRV(this, rateFunction, streamNum = 3),
                        maxNumber, lastTime)
                Form.EVENT_GENERATOR_WORKAROUND ->
                    NHPPPiecewiseRateFunctionEventGenerator(this,
                        { activate(Specimen().arrive) }, rateFunction, 3,
                        maxNumberOfEvents = maxNumber, timeOfTheLastEvent = lastTime)
            }
        }

        override fun initialize() {
            starts.clear()
        }
    }

    private fun run(
        form: Form,
        length: Double = 200.0,
        maxNumber: Long = Long.MAX_VALUE,
        lastTime: Double = Double.POSITIVE_INFINITY,
        withProcess: Boolean = true
    ): List<Double> {
        val m = Model("NHPPEntities", autoCSVReports = false)
        val a = Arrivals(m, form, maxNumber, lastTime, rates(), withProcess)
        m.numberOfReplications = 1
        m.lengthOfReplication = length
        m.simulate()
        return a.starts.toList()
    }

    @Test
    fun bothFormsGiveTheWorkaroundsArrivalTimes() {
        val expected = run(Form.EVENT_GENERATOR_WORKAROUND)
        assertTrue(expected.size > 100)
        assertEquals(expected, run(Form.RATE_FUNCTION))
        assertEquals(expected, run(Form.TIME_BTW_EVENTS))
    }

    @Test
    fun aRepeatingPatternKeepsItsCountPerCycle() {
        // 0.5 * 10 + 2.0 * 10 = 25 expected arrivals per cycle of 20
        val cycles = 2_000
        val starts = run(Form.RATE_FUNCTION, length = 20.0 * cycles)
        // 50,000 expected arrivals: the standard error of the count per cycle is about 0.11
        assertEquals(25.0, starts.size.toDouble() / cycles, 0.45)
        // the second half of each cycle has four times the rate of the first
        val late = starts.count { it % 20.0 >= 10.0 }
        assertEquals(4.0, late.toDouble() / (starts.size - late), 0.15)
    }

    @Test
    fun theMaximumNumberAndTheLastTimeStopIt() {
        assertEquals(7, run(Form.RATE_FUNCTION, maxNumber = 7).size)
        val starts = run(Form.RATE_FUNCTION, lastTime = 30.0)
        assertTrue(starts.isNotEmpty())
        assertTrue(starts.all { it <= 30.0 })
    }

    @Test
    fun anEntityWithoutADefaultProcessThrows() {
        val e = assertThrows<IllegalArgumentException> { run(Form.RATE_FUNCTION, withProcess = false) }
        assertTrue(e.message!!.startsWith("There was no default process specified for the entity"))
    }
}

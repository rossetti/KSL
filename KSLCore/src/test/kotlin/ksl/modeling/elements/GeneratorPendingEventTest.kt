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

package ksl.modeling.elements

import ksl.modeling.nhpp.NHPPPiecewiseRateFunctionEventGenerator
import ksl.modeling.nhpp.PiecewiseConstantRateFunction
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals

/**
 *  A generator's pending event is the one it scheduled last, not only its first: suspending or turning
 *  off the generator cancels it, and `isEventPending` reports it, after the first event as before it.
 */
class GeneratorPendingEventTest {

    private class Arrivals(parent: ModelElement, nhpp: Boolean) : ModelElement(parent, "Arrivals") {
        val times = mutableListOf<Double>()
        val pendingAt = mutableMapOf<Double, Boolean>()

        val generator: EventGeneratorIfc = if (nhpp) {
            // a very high constant rate, so the arrivals come quickly
            NHPPPiecewiseRateFunctionEventGenerator(
                this, { times.add(time) },
                PiecewiseConstantRateFunction(doubleArrayOf(100.0), doubleArrayOf(20.0)), 3, name = "Gen"
            )
        } else {
            EventGenerator(this, { times.add(time) }, ConstantRV(1.0), ConstantRV(1.0), name = "Gen")
        }

        override fun initialize() {
            times.clear()
            schedule(::look, 0.5)
            schedule(::look, 1.5)
            schedule(::suspend, 2.5)
            schedule(::resume, 5.5)
            schedule(::turnOff, 7.7)
        }

        private fun look(e: KSLEvent<Nothing>) {
            pendingAt[time] = generator.isEventPending
        }

        private fun suspend(e: KSLEvent<Nothing>) {
            generator.suspend()
            pendingAt[time] = generator.isEventPending
        }

        private fun resume(e: KSLEvent<Nothing>) {
            generator.resume()
        }

        private fun turnOff(e: KSLEvent<Nothing>) {
            generator.turnOffGenerator()
            pendingAt[time] = generator.isEventPending
        }
    }

    private fun run(nhpp: Boolean): Arrivals {
        val m = Model("Pending", autoCSVReports = false)
        val a = Arrivals(m, nhpp)
        m.numberOfReplications = 1
        m.lengthOfReplication = 20.0
        m.simulate()
        return a
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun theLatestEventIsThePendingOne(nhpp: Boolean) {
        val a = run(nhpp)
        assertEquals(true, a.pendingAt[0.5], "pending before the first event")
        assertEquals(true, a.pendingAt[1.5], "pending after the first event")
        assertEquals(false, a.pendingAt[2.5], "pending after suspend")
        assertEquals(false, a.pendingAt[7.7], "pending after turning off")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun noArrivalWhileSuspendedOrAfterTurningOff(nhpp: Boolean) {
        val a = run(nhpp)
        assertEquals(0, a.times.count { it > 2.5 && it <= 5.5 }, "arrivals while suspended: ${a.times}")
        assertEquals(0, a.times.count { it > 7.7 }, "arrivals after turning off: ${a.times}")
        if (!nhpp) assertEquals(listOf(1.0, 2.0, 6.5, 7.5), a.times)
    }
}

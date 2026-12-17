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

package ksl.modeling.entity.guiderules

import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.nhpp.PiecewiseConstantRateFunction
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  Cases of the entity guide's fourth way to generate entities, arrivals whose rate varies over time:
 *  after the rate function's last interval the pattern repeats by default; a number as the last rate
 *  continues at that rate; `rateMultiplier` scales the current replication only.
 */
class EntityNhppArrivalsCasesTest {

    /** 4 per hour for 2 hours, then none for 2 hours. */
    private fun rates() = PiecewiseConstantRateFunction(doubleArrayOf(2.0, 2.0), doubleArrayOf(4.0, 0.0))

    private class Arrivals(
        parent: ModelElement,
        rateFunction: PiecewiseConstantRateFunction,
        lastRate: Double,
        private val multiplier: Double?
    ) : ProcessModel(parent, "Arrivals") {
        val starts = mutableListOf<Double>()
        val perReplication = mutableListOf<List<Double>>()

        private inner class Specimen : Entity() {
            val default: KSLProcess = process(isDefaultProcess = true) { starts.add(time) }
        }

        val arrivals = NHPPEntityGenerator(::Specimen, rateFunction, streamNum = 3, lastRate = lastRate)

        override fun initialize() {
            starts.clear()
            if (multiplier != null && model.currentReplicationNumber == 1) arrivals.rateMultiplier = multiplier
        }

        override fun replicationEnded() {
            perReplication.add(starts.toList())
        }
    }

    private fun run(lastRate: Double = Double.NaN, multiplier: Double? = null, reps: Int = 50): Arrivals {
        val m = Model("NhppCases", autoCSVReports = false)
        val a = Arrivals(m, rates(), lastRate, multiplier)
        m.numberOfReplications = reps
        m.lengthOfReplication = 8.0
        m.simulate()
        return a
    }

    @Test
    @DisplayName("the default last rate repeats the pattern")
    fun theDefaultRepeats() {
        val all = run().perReplication.flatten()
        // two cycles of 4 hours: arrivals only in the first 2 hours of each
        assertTrue(all.all { it % 4.0 < 2.0 }, "an arrival where the rate is 0")
        assertTrue(all.count { it >= 4.0 } > 300, "the second cycle has arrivals")
    }

    @Test
    @DisplayName("a number as the last rate continues at that rate once the pattern ends")
    fun aLastRateContinues() {
        val a = run(lastRate = 3.0)
        val after = a.perReplication.flatten().count { it >= 4.0 }
        // 4 hours at 3 per hour over 50 replications: 600 expected
        assertEquals(600.0, after.toDouble(), 75.0)
    }

    @Test
    @DisplayName("rateMultiplier scales the current replication only")
    fun theMultiplierLastsOneReplication() {
        val a = run(multiplier = 10.0, reps = 2)
        // 2 hours at 40 per hour in each of two cycles, against 8 per cycle after the reset
        assertTrue(a.perReplication[0].size > 110, "replication 1 count ${a.perReplication[0].size}")
        assertTrue(a.perReplication[1].size < 35, "replication 2 count ${a.perReplication[1].size}")
    }
}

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

import ksl.modeling.spatial.DistancesModel
import ksl.simulation.Model
import ksl.simulation.ModelElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `moveTo` with a location name moves exactly as `moveTo` with the location does. */
class MoveToByNameTest {

    private class Walk(parent: ModelElement, private val byName: Boolean, private val target: String) :
        ProcessModel(parent, "Walk") {
        val dm = DistancesModel().apply { addDistance("A", "B", 12.0, symmetric = true) }

        init {
            spatialModel = dm
        }

        var took = Double.NaN
        var endedAt: String? = null
        var failure: Throwable? = null

        private inner class Walker : Entity() {
            val p: KSLProcess = process {
                currentLocation = dm.location("A")!!
                val t0 = time
                try {
                    if (byName) moveTo(target, 4.0) else moveTo(dm.location(target)!!, 4.0)
                } catch (e: IllegalArgumentException) {
                    failure = e
                }
                took = time - t0
                endedAt = currentLocation.name
            }
        }

        override fun initialize() {
            activate(Walker().p)
        }
    }

    private fun walk(byName: Boolean, target: String = "B"): Walk {
        val m = Model("MoveToByName", autoCSVReports = false)
        val w = Walk(m, byName, target)
        m.numberOfReplications = 1
        m.lengthOfReplication = 100.0
        m.simulate()
        return w
    }

    @Test
    fun aNameMovesAsTheLocationDoes() {
        val byName = walk(true)
        val byLocation = walk(false)
        assertEquals(3.0, byName.took, 1.0e-12)
        assertEquals(byLocation.took, byName.took, 0.0)
        assertEquals(byLocation.endedAt, byName.endedAt)
    }

    @Test
    fun anUnknownNameRaisesNamingIt() {
        val w = walk(true, target = "Nowhere")
        assertTrue("Nowhere" in (w.failure?.message ?: ""), w.failure?.message)
    }
}

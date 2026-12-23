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
package ksl.modeling.fleet.hooks

import ksl.modeling.entity.ProcessModel
import ksl.modeling.fleet.FreePathFleet
import ksl.modeling.fleet.FreePathVehicle
import ksl.modeling.fleet.policies.ReassigningPolicy
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.MovePurpose
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FleetGateRetaskTest {

    /**
     * Two vans on a plane, at 10: Near at Depot (0,0) and Far at (400,0). One load waits at Press (100,0) for Ship
     * (100,100). Near is sent; its gate halts it at x = 30. The shipped re-tasking rule decides.
     */
    private class Site(parent: ModelElement) : ProcessModel(parent, "Site") {
        val plane = Euclidean2DPlane()

        init {
            spatialModel = plane
        }

        val places = listOf(
            plane.Point(0.0, 0.0, "Depot"), plane.Point(100.0, 0.0, "Press"),
            plane.Point(400.0, 0.0, "Far"), plane.Point(100.0, 100.0, "Ship")
        )
        val fleet = FreePathFleet(this, plane, places, ReassigningPolicy(improvementThreshold = 50.0), name = "Fleet")
        val near = FreePathVehicle(fleet, "Depot", ConstantRV(10.0), name = "Near", stepSize = 5.0)
        val far = FreePathVehicle(fleet, "Far", ConstantRV(10.0), name = "Far", stepSize = 5.0)
        var deliveredAt = Double.NaN
        var nearAvailableWhileHalted = true
        var resumeFromAgentAt: Double? = null

        init {
            near.addMovementGate("hold") { _, at -> at.x < 30.0 - 1.0e-9 }
        }

        inner class Load : Entity("Load") {
            val p = process {
                currentLocation = fleet.space.requireLocation("Press")
                transportByFleet(fleet, "Ship", origin = "Press")
                deliveredAt = time
            }
        }

        override fun initialize() {
            activate(Load().p)
            schedule(this::look, 10.0)
        }

        @Suppress("UNUSED_PARAMETER")
        private fun look(e: KSLEvent<Nothing>) {
            nearAvailableWhileHalted = near.isAvailable
            // the dispatcher declines a halted vehicle however it is declared
            fleet.dispatcher.declareAvailable(near)
            nearAvailableWhileHalted = nearAvailableWhileHalted || near.isAvailable
        }
    }

    @Test
    @DisplayName("A gate halt on a vehicle holding a revocable task gets the task taken back, even in a quiet model")
    fun haltedVehiclesTaskIsTakenBack() {
        val model = Model("Retask", autoCSVReports = false)
        val site = Site(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 200.0
        model.simulate()
        assertTrue(site.near.isHaltedByGate)
        assertFalse(site.nearAvailableWhileHalted, "a halted vehicle is offered no work")
        assertEquals(3.0 + 300.0 / 10.0 + 100.0 / 10.0, site.deliveredAt, 1.0e-9)
        assertEquals(1.0, site.fleet.dispatcher.numAssignmentsRevoked.value)
    }

    @Test
    @DisplayName("A gate-halted fleet body cannot be re-aimed directly, and resuming it through the resource ends the halt")
    fun bodyCannotBeReaimedButCanBeResumed() {
        val shop = FleetHookShop.run(guided = false) { s ->
            val v = s.vehicle as FreePathVehicle
            v.addMovementGate("hold") { _, at -> at.x < 30.0 - 1.0e-9 }
            s.actions.add(10.0 to {
                val e = assertThrows<IllegalStateException> {
                    v.resource.beginTravelTo(s.fleet.space.requireLocation("Press"), MovePurpose.SERVICE, v.agent!!)
                }
                assertTrue(e.message!!.contains("FleetVehicle.resumeHalted"), e.message)
                v.removeMovementGate("hold")
                v.resource.resumeHalted()
            })
        }
        assertEquals(10.0 + 70.0 / 10.0, shop.deliveredAt, 1.0e-9)
        assertFalse(shop.vehicle.isHaltedByGate)
    }

    @Test
    @DisplayName("The halting gate's name is cleared at the next replication")
    fun nameClearedEachReplication() {
        val names = mutableListOf<String?>()
        val model = Model("NameReset", autoCSVReports = false)
        val shop = FleetHookShop(model, guided = false)
        (shop.vehicle as FreePathVehicle).addMovementGate("hold") { _, at -> at.x < 30.0 - 1.0e-9 }
        shop.actions.add(1.0 to { names.add(shop.vehicle.haltingGateName) })
        shop.actions.add(50.0 to { names.add(shop.vehicle.haltingGateName) })
        model.numberOfReplications = 2
        model.lengthOfReplication = 100.0
        model.simulate()
        assertEquals(listOf(null, "hold", null, "hold"), names)
    }
}

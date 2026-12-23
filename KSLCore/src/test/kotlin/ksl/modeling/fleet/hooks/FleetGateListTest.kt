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

import ksl.modeling.agv.AgvVehicle
import ksl.modeling.fleet.Battery
import ksl.modeling.fleet.FreePathVehicle
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FleetGateListTest {

    @Test
    @DisplayName("The fleet's own gate is asked first and is not one of the modeler's named gates")
    fun fleetGateFirstAndUnnamed() {
        for (guided in listOf(false, true)) {
            var askedWhileFlat = 0
            var flatAt = Double.NaN
            // flat after 50 of travel: the fleet's own gate strands the vehicle there
            val shop = FleetHookShop.run(guided, battery = Battery(capacity = 50.0, chargePerDistance = 1.0)) { s ->
                val watch = { _: Any -> if (s.vehicle.stateOfCharge <= 0.0) askedWhileFlat++; true }
                when (val v = s.vehicle) {
                    is FreePathVehicle -> v.addMovementGate("watch") { veh, _ -> watch(veh) }
                    is AgvVehicle -> v.addMovementGate("watch") { veh, _ -> watch(veh) }
                }
                s.actions.add(100.0 to { flatAt = s.vehicle.stateOfCharge })
            }
            val names = when (val v = shop.vehicle) {
                is FreePathVehicle -> v.movementGateNames
                is AgvVehicle -> v.movementGateNames
                else -> emptyList()
            }
            assertEquals(listOf("watch"), names, "guided=$guided")
            assertEquals(0, askedWhileFlat, "the fleet's refusal stops the walk before the modeler's gate (guided=$guided)")
            assertTrue(flatAt <= 0.0, "guided=$guided")
            assertFalse(shop.vehicle.isHaltedByGate, "a stranding is the fleet's halt, not a modeler's (guided=$guided)")
            assertNull(shop.vehicle.haltingGateName)
        }
    }
}

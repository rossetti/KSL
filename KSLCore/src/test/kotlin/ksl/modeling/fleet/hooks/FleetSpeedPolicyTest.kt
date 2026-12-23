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
import ksl.modeling.fleet.FreePathVehicle
import ksl.modeling.guidedpath.GuidedMovementListenerIfc
import ksl.modeling.guidedpath.GuidedStep
import ksl.modeling.spatial.FreePathMovementListenerIfc
import ksl.modeling.spatial.FreePathStep
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.SpeedPolicyIfc
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FleetSpeedPolicyTest {

    @Test
    @DisplayName("A free-path vehicle's policy is handed the vehicle, and the fleet keeps quoting its own speed")
    fun freePathPolicyIsHandedTheVehicle() {
        val handed = mutableListOf<FreePathVehicle>()
        var nominal = Double.NaN
        var current = Double.NaN
        val shop = FleetHookShop.run(guided = false) { s ->
            val v = s.vehicle as FreePathVehicle
            v.speedPolicy = SpeedPolicyIfc<FreePathStep<FreePathVehicle>> { st -> handed.add(st.vehicle); 5.0 }
            s.actions.add(3.0 to { nominal = v.nominalVelocity; current = v.currentVelocity })
        }
        assertTrue(handed.isNotEmpty() && handed.all { it === shop.vehicle })
        assertEquals(10.0, nominal)
        assertEquals(5.0, current)
        assertEquals(100.0 / 5.0, shop.deliveredAt, 1.0e-9)
    }

    @Test
    @DisplayName("Setting the resource's own policy replaces the vehicle's, whose getter then reads null")
    fun resourcePolicyReplacesTheVehicles() {
        FleetHookShop.run(guided = false) { s ->
            val v = s.vehicle as FreePathVehicle
            val policy = SpeedPolicyIfc<FreePathStep<FreePathVehicle>> { 5.0 }
            v.speedPolicy = policy
            assertSame(policy, v.speedPolicy)
            v.resource.speedPolicy = SpeedPolicyIfc { 7.0 }
            assertNull(v.speedPolicy)
        }
    }

    @Test
    @DisplayName("An AGV's policy is handed the vehicle")
    fun agvPolicyIsHandedTheVehicle() {
        val handed = mutableListOf<AgvVehicle>()
        val shop = FleetHookShop.run(guided = true) { s ->
            (s.vehicle as AgvVehicle).speedPolicy =
                SpeedPolicyIfc<GuidedStep<AgvVehicle>> { st -> handed.add(st.vehicle); 5.0 }
        }
        assertTrue(handed.isNotEmpty() && handed.all { it === shop.vehicle })
        assertEquals(200.0 / 5.0, shop.deliveredAt, 1.0e-9)
    }

    @Test
    @DisplayName("Vehicle-typed listeners are told with the vehicle, and detaching the last stops the telling")
    fun listenersAreToldWithTheVehicle() {
        val told = mutableListOf<String>()
        FleetHookShop.run(guided = false) { s ->
            val v = s.vehicle as FreePathVehicle
            v.attachMovementListener(object : FreePathMovementListenerIfc<FreePathVehicle> {
                override fun arrived(vehicle: FreePathVehicle, at: LocationIfc) {
                    told.add("${vehicle.name} arrived ${at.name}")
                }
            })
        }
        FleetHookShop.run(guided = true) { s ->
            val v = s.vehicle as AgvVehicle
            v.attachMovementListener(object : GuidedMovementListenerIfc<AgvVehicle> {
                override fun arrived(vehicle: AgvVehicle) {
                    told.add("${vehicle.name} arrived ${vehicle.frontZone?.name}")
                }
            })
        }
        assertEquals(2, told.size, "$told")
        assertEquals("Van arrived Press", told[0])
        assertTrue(told[1].startsWith("Van arrived"), told[1])
    }
}

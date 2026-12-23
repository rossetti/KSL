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
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FleetGateHaltTest {

    private class Seen {
        var halted = false
        var name: String? = null
        var outOfService = Double.NaN
        var onTask = Double.NaN
        var canResume = false
        var canResumeBefore = true
    }

    /** Adds the vehicle-typed gate named "hold" that refuses past the point given, on either kind of vehicle. */
    private fun hold(shop: FleetHookShop) {
        when (val v = shop.vehicle) {
            is FreePathVehicle -> v.addMovementGate("hold") { _, at -> at.x < 30.0 - 1.0e-9 }
            is AgvVehicle -> v.addMovementGate("hold") { _, zone -> zone.name != "AB.Zone2" }
        }
    }

    private fun release(shop: FleetHookShop) {
        when (val v = shop.vehicle) {
            is FreePathVehicle -> v.removeMovementGate("hold")
            is AgvVehicle -> v.removeMovementGate("hold")
        }
    }

    private fun haltAndResume(guided: Boolean) {
        val seen = Seen()
        val sink = StateSink()
        val shop = FleetHookShop.run(guided, sink) { s ->
            hold(s)
            s.actions.add(1.0 to { seen.canResumeBefore = s.vehicle.canResumeHalted() })
            s.actions.add(10.0 to {
                seen.halted = s.vehicle.isHaltedByGate
                seen.name = s.vehicle.haltingGateName
                seen.outOfService = s.fleet.numVehiclesOutOfService.value
                seen.onTask = s.fleet.numVehiclesOnTask.value
                seen.canResume = s.vehicle.canResumeHalted()
            })
            s.actions.add(20.0 to {
                release(s)
                s.vehicle.resumeHalted()
            })
        }
        assertFalse(seen.canResumeBefore)
        assertTrue(seen.halted)
        assertEquals("hold", seen.name)
        assertEquals(1.0, seen.outOfService, "a gate-halted vehicle counts as out of service")
        assertEquals(0.0, seen.onTask)
        assertTrue(seen.canResume)
        assertTrue(sink.states.any { it.second == "HALTED" }, "${sink.states}")
        val haltedAt = sink.states.indexOfFirst { it.second == "HALTED" }
        assertEquals("ON_TASK", sink.states[haltedAt + 1].second, "the halt ends back on task")
        assertEquals(20.0 + (if (guided) 150.0 else 70.0) / 10.0, shop.deliveredAt, 1.0e-9)
        assertFalse(shop.vehicle.isHaltedByGate)
        assertNull(shop.vehicle.haltingGateName)
    }

    @Test
    @DisplayName("A modeler's gate halts a free-path vehicle until the modeler resumes it, out of service meanwhile")
    fun freePathHaltAndResume() = haltAndResume(guided = false)

    @Test
    @DisplayName("A modeler's gate halts an AGV until the modeler resumes it, out of service meanwhile")
    fun agvHaltAndResume() = haltAndResume(guided = true)

    @Test
    @DisplayName("A vehicle nobody resumes stays halted and its load is not delivered")
    fun unresumedStaysHalted() {
        for (guided in listOf(false, true)) {
            val shop = FleetHookShop.run(guided) { hold(it) }
            assertTrue(shop.vehicle.isHaltedByGate, "guided=$guided")
            assertTrue(shop.deliveredAt.isNaN())
        }
    }

    @Test
    @DisplayName("Resuming a vehicle that no gate halted throws, and so does halting a fleet body directly")
    fun misuseThrows() {
        FleetHookShop.run(guided = false) { s ->
            val v = s.vehicle as FreePathVehicle
            s.actions.add(1.0 to {
                assertThrows<IllegalStateException> { v.resumeHalted() }
                assertFalse(v.resource.canHalt)
                assertThrows<IllegalStateException> { v.resource.halt() }
            })
        }
    }

    @Test
    @DisplayName("A gate that resumes a vehicle from inside the gate throws")
    fun resumingFromAGateThrows() {
        assertThrows<IllegalStateException> {
            FleetHookShop.run(guided = false) { s ->
                (s.vehicle as FreePathVehicle).addMovementGate("g") { v, _ -> v.resumeHalted(); true }
            }
        }
    }

    @Test
    @DisplayName("The resource of a free-path vehicle the fleet halted for a flat battery refuses resumeHalted")
    fun fleetsOwnHaltRefusesResourceResume() {
        var haltedByFleet = false
        var predicted: Boolean? = null
        var refusal: Throwable? = null
        FleetHookShop.run(false, battery = ksl.modeling.fleet.Battery(capacity = 50.0, chargePerDistance = 1.0)) { s ->
            val v = s.vehicle as FreePathVehicle
            v.attachMovementListener(object : ksl.modeling.spatial.FreePathMovementListenerIfc<FreePathVehicle> {
                override fun halted(vehicle: FreePathVehicle, at: ksl.modeling.spatial.LocationIfc, gateName: String?) {
                    if (gateName != null || haltedByFleet) return
                    // from an event, outside the callback, where only the fleet's halt can refuse it
                    s.soon {
                        if (vehicle.resource.isHalted && !haltedByFleet) {
                            haltedByFleet = true
                            predicted = vehicle.resource.canResumeHalted()
                            refusal = runCatching { vehicle.resource.resumeHalted() }.exceptionOrNull()
                        }
                    }
                }
            })
        }
        assertTrue(haltedByFleet, "the battery ran flat on the way")
        assertEquals(false, predicted)
        assertTrue(refusal is IllegalStateException, "got $refusal")
    }
}

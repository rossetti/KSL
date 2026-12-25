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
package ksl.modeling.spatial.hooks

import ksl.modeling.spatial.FreePathMovementListenerIfc
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.SpeedPolicyIfc
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FreePathMovementListenerTest {

    /** Writes each call into the yard's log. */
    private class Logger(val yard: FreePathHookYard) : FreePathMovementListenerIfc<MovableResource> {
        private fun t() = "%.3f".format(yard.time)
        override fun journeyStarted(vehicle: MovableResource, destination: LocationIfc) {
            yard.log.add("journeyStarted ${destination.name} at ${t()}")
        }
        override fun legStarted(vehicle: MovableResource, from: LocationIfc, to: LocationIfc, velocity: Double) {
            yard.log.add("legStarted ${if (from.name.startsWith("ID_")) "part-way" else from.name} to ${to.name} at $velocity")
        }
        override fun stepCompleted(vehicle: MovableResource, at: LocationIfc) {
            yard.log.add("step")
        }
        override fun halted(vehicle: MovableResource, at: LocationIfc, gateName: String?) {
            yard.log.add("halted by $gateName at x=${at.x}")
        }
        override fun resumed(vehicle: MovableResource) {
            yard.log.add("resumed at ${t()}")
        }
        override fun arrived(vehicle: MovableResource, at: LocationIfc) {
            yard.log.add("arrived ${at.name} at ${t()}")
        }
    }

    @Test
    @DisplayName("A journey tells its start, its leg, each step and its arrival, before the driver wakes")
    fun aJourneyInOrder() {
        val yard = FreePathHookYard.run { it.cart.attachMovementListener(Logger(it)) }
        val log = yard.log.filter { it != "step" }
        assertEquals(
            listOf(
                "journeyStarted B at 0.000", "legStarted A to B at 10.0",
                "arrived B at 10.000", "driver woke at 10.000 arrived=true"
            ),
            log
        )
        assertEquals(10, yard.log.count { it == "step" }, "every step, the last one included")
    }

    @Test
    @DisplayName("A redirection is told when it takes effect, at the next boundary")
    fun redirectionIsToldAtTheBoundary() {
        val yard = FreePathHookYard.run { y ->
            y.cart.attachMovementListener(Logger(y))
            y.actions.add(2.5 to { y.cart.beginTravelTo(y.c, ksl.modeling.spatial.MovePurpose.SERVICE, y.driver) })
        }
        val i = yard.log.indexOf("journeyStarted C at 3.000")
        assertTrue(i > 0, "${yard.log}")
        assertEquals("legStarted part-way to C at 10.0", yard.log[i + 1])
    }

    @Test
    @DisplayName("A named gate halts the resource, records its name, and wakes a passive driver")
    fun gateHaltsAndIsNamed() {
        var nameWhileHalted: String? = "unset"
        val yard = FreePathHookYard.run { y ->
            y.cart.attachMovementListener(Logger(y))
            y.cart.addMovementGate("light") { _, at -> at.x < 50.0 - 1.0e-9 }
            y.actions.add(20.0 to { nameWhileHalted = y.cart.haltingGateName })
        }
        assertEquals("light", nameWhileHalted)
        assertTrue("halted by light at x=50.0" in yard.log, "${yard.log}")
        assertEquals(listOf(false), yard.outcomes, "the driver woke to a halt, not an arrival")
        assertTrue(yard.cart.isHalted)
    }

    @Test
    @DisplayName("Resuming a gate-halted resource tells resumed and clears the gate's name")
    fun resumeTellsAndClears() {
        val yard = FreePathHookYard.run { y ->
            y.trips = listOf(y.b)
            y.cart.attachMovementListener(Logger(y))
            y.cart.addMovementGate("light") { _, at -> at.x < 50.0 - 1.0e-9 }
            y.actions.add(20.0 to {
                y.cart.removeMovementGate("light")
                y.cart.resumeHalted()
            })
        }
        assertTrue("resumed at 20.000" in yard.log, "${yard.log}")
        assertTrue("arrived B at 25.000" in yard.log, "${yard.log}")
        assertNull(yard.cart.haltingGateName)
        assertFalse(yard.cart.isHalted)
    }

    @Test
    @DisplayName("Gates are asked in the order added, a replaced gate keeps its place, and the first refusal names the halt")
    fun gateOrderAndReplacement() {
        val asked = mutableListOf<String>()
        val yard = FreePathHookYard.run { y ->
            y.cart.addMovementGate("first") { _, _ -> asked.add("first"); true }
            y.cart.addMovementGate("second") { _, _ -> asked.add("second"); true }
            y.cart.addMovementGate("first") { _, _ -> asked.add("first again"); false }
        }
        assertEquals(listOf("first", "second"), yard.cart.movementGateNames)
        assertEquals(listOf("first again"), asked)
        assertTrue(yard.cart.removeMovementGate("second"))
        assertFalse(yard.cart.removeMovementGate("second"))
        assertThrows<IllegalArgumentException> { yard.cart.addMovementGate(" ") { _, _ -> true } }
    }

    @Test
    @DisplayName("The deprecated continuation gate on the clockwork still halts a journey")
    @Suppress("DEPRECATION")
    fun deprecatedGateStillWorks() {
        val model = ksl.simulation.Model("DeprecatedGate", autoCSVReports = false)
        val yard = ClockworkYard(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        model.simulate()
        assertTrue(yard.movement.isHalted)
        assertEquals(50.0, yard.placed.x, 1.0e-9)
    }

    /** The public clockwork driven over a plane by hand, with the old single gate. */
    private class ClockworkYard(parent: ksl.simulation.ModelElement) : ksl.modeling.entity.ProcessModel(parent, "Clockwork") {
        val plane = ksl.modeling.spatial.Euclidean2DPlane()
        var placed: LocationIfc = plane.Point(0.0, 0.0, "Start")
        val end = plane.Point(100.0, 0.0, "End")
        private val path = object : ksl.modeling.spatial.MovePathIfc {
            override val positionNow: LocationIfc get() = placed
            override fun distanceBetween(from: LocationIfc, to: LocationIfc) = plane.distance(from, to)
            override fun isReachable(destination: LocationIfc) = true
            override fun positionAlong(from: LocationIfc, to: LocationIfc, fraction: Double): LocationIfc =
                plane.Point(from.x + (to.x - from.x) * fraction, from.y + (to.y - from.y) * fraction)
            override fun placeAt(location: LocationIfc) {
                placed = location
            }
        }

        @Suppress("DEPRECATION")
        val movement = ksl.modeling.spatial.InterpolatedMovement(this, path, 10.0, { 10.0 }).also {
            it.continuationGate = { placed.x < 50.0 - 1.0e-9 }
        }

        inner class Driver : Entity("Driver") {
            val p = process {
                val q = movement.beginTravelTo(end, this@Driver)
                if (q != null) hold(q)
            }
        }

        override fun initialize() {
            placed = plane.Point(0.0, 0.0, "Start")
            activate(Driver().p)
        }
    }

    @Test
    @DisplayName("A listener, a gate or a policy that commands a vehicle throws, and the model says it is in a callback")
    fun callbacksMayNotCommand() {
        var seen = false
        val fromListener = assertThrows<IllegalStateException> {
            FreePathHookYard.run { y ->
                y.cart.attachMovementListener(object : FreePathMovementListenerIfc<MovableResource> {
                    override fun stepCompleted(vehicle: MovableResource, at: LocationIfc) {
                        seen = y.model.isInMovementCallback
                        vehicle.halt()
                    }
                })
            }
        }
        assertTrue(seen)
        assertTrue(fromListener.message!!.contains("Model.isInMovementCallback"), fromListener.message)
        assertThrows<IllegalStateException> {
            FreePathHookYard.run { y ->
                y.cart.addMovementGate("g") { r, _ -> r.resumeHalted(); true }
            }
        }
        assertThrows<IllegalStateException> {
            FreePathHookYard.run { y ->
                y.cart.speedPolicy = SpeedPolicyIfc { s ->
                    s.vehicle.beginTravelTo(y.c, ksl.modeling.spatial.MovePurpose.SERVICE, y.driver); 10.0
                }
            }
        }
    }

    @Test
    @DisplayName("Outside a callback the model says it is not in one")
    fun notInACallbackOutside() {
        var inside = true
        FreePathHookYard.run { y -> y.actions.add(1.0 to { inside = y.model.isInMovementCallback }) }
        assertFalse(inside)
    }

    @Test
    @DisplayName("A redirection that a halt cuts off is told when the resumed journey plans its leg")
    fun redirectionCutOffByAHaltIsTold() {
        val yard = FreePathHookYard.run { y ->
            y.cart.attachMovementListener(Logger(y))
            var refused = false
            y.cart.addMovementGate("stop") { _, _ -> if (!refused && y.time > 2.9) { refused = true; false } else true }
            y.actions.add(2.5 to { y.cart.beginTravelTo(y.c, ksl.modeling.spatial.MovePurpose.SERVICE, y.driver) })
            y.actions.add(10.0 to { y.cart.resumeHalted() })
        }
        val starts = yard.log.filter { it.startsWith("journeyStarted") }
        assertEquals(listOf("journeyStarted B at 0.000", "journeyStarted C at 10.000"), starts, "${yard.log}")
        val i = yard.log.indexOf("journeyStarted C at 10.000")
        assertEquals("resumed at 10.000", yard.log[i - 1])
        assertTrue(yard.log[i + 1].startsWith("legStarted part-way to C"))
        assertTrue(yard.log.last().startsWith("arrived C"))
    }

    @Test
    @DisplayName("A resource halted on the step that reaches its destination arrives when sent there")
    fun haltedAtTheDestinationArrivesWhenSentThere() {
        var sent: Any? = "unset"
        val yard = FreePathHookYard.run { y ->
            y.cart.attachMovementListener(Logger(y))
            var refused = false
            y.cart.addMovementGate("end") { _, at -> if (!refused && at.x > 99.0) { refused = true; false } else true }
            y.actions.add(20.0 to { sent = y.cart.beginTravelTo(y.b, ksl.modeling.spatial.MovePurpose.SERVICE, y.driver) })
        }
        assertNull(sent, "already there")
        assertFalse(yard.cart.isHalted)
        assertFalse(yard.cart.isTravelling)
        assertNull(yard.cart.haltingGateName)
        assertEquals(
            listOf("halted by end at x=100.0", "resumed at 20.000", "arrived B at 20.000"),
            yard.log.filterNot { it.startsWith("driver") }.takeLast(3)
        )
    }

    @Test
    @DisplayName("A halted resource sent to where it stands arrives, by an equal location or on the way elsewhere")
    fun haltedAndSentToWhereItStandsArrives() {
        for ((stop, expected) in listOf(
            100.0 to listOf("resumed at 20.000", "arrived Here at 20.000"),
            50.0 to listOf("resumed at 20.000", "journeyStarted Here at 20.000", "arrived Here at 20.000")
        )) {
            var sent: Any? = "unset"
            val yard = FreePathHookYard.run { y ->
                y.cart.attachMovementListener(Logger(y))
                y.cart.addMovementGate("stop") { _, at -> at.x < stop - 1.0e-9 }
                y.actions.add(20.0 to {
                    y.cart.removeMovementGate("stop")
                    sent = y.cart.beginTravelTo(y.plane.Point(stop, 0.0, "Here"), ksl.modeling.spatial.MovePurpose.SERVICE, y.driver)
                })
            }
            assertNull(sent, "already there")
            assertFalse(yard.cart.isHalted)
            assertFalse(yard.cart.isTravelling)
            assertNull(yard.cart.haltingGateName)
            assertEquals(expected, yard.log.takeLast(expected.size))
        }
    }

    @Test
    @DisplayName("A redirection never told is told when the resource, halted there, is sent there")
    fun anUntoldRedirectionToWhereItIsHaltedIsTold() {
        val yard = FreePathHookYard.run { y ->
            y.cart.attachMovementListener(Logger(y))
            val here = y.plane.Point(45.0, 0.0, "Here")
            fun send() = y.cart.beginTravelTo(here, ksl.modeling.spatial.MovePurpose.SERVICE, y.driver)
            y.actions.add(4.2 to { send() })
            y.actions.add(4.5 to { y.cart.halt() })
            y.actions.add(6.0 to { send() })
        }
        assertEquals(listOf("resumed at 6.000", "journeyStarted Here at 6.000", "arrived Here at 6.000"), yard.log.takeLast(3))
    }

    @Test
    @DisplayName("A gate or a listener that terminates the driver ends the journey there, with nothing left halted")
    fun aCallbackThatTerminatesTheDriver() {
        for (byGate in listOf(true, false)) {
            val m = ksl.simulation.Model("Terminates$byGate", autoCSVReports = false)
            val lot = object : ksl.modeling.entity.ProcessModel(m, "Lot") {
                val plane = ksl.modeling.spatial.Euclidean2DPlane().also { spatialModel = it }
                val cart = ksl.modeling.spatial.MovableResourceWithQ(this, plane.Point(0.0, 0.0, "A"), ksl.utilities.random.rvariable.ConstantRV(10.0), name = "Cart")
                inner class Driver : Entity() {
                    val p = process { seize(cart); driveTo(cart, plane.Point(100.0, 0.0, "B")) }
                }
                lateinit var driver: Driver
                override fun initialize() {
                    driver = Driver()
                    activate(driver.p)
                }
            }
            fun stop() { if (lot.driver.currentProcess != null) lot.driver.terminateProcess() }
            lot.cart.stepSize = 10.0
            lot.cart.addMovementGate("stop") { _, at -> if (byGate && at.x > 49.0) stop(); at.x < 49.0 }
            lot.cart.attachMovementListener(object : FreePathMovementListenerIfc<MovableResource> {
                override fun stepCompleted(vehicle: MovableResource, at: LocationIfc) {
                    if (!byGate && at.x > 49.0) stop()
                }
            })
            m.numberOfReplications = 1
            m.lengthOfReplication = 30.0
            m.simulate()
            assertEquals(50.0, lot.cart.currentLocation.x, 1.0e-9)
            assertFalse(lot.cart.isTravelling)
            assertFalse(lot.cart.isHalted)
            assertNull(lot.cart.haltingGateName, "by gate $byGate")
            assertEquals(0, lot.cart.numBusy)
        }
    }

    @Test
    @DisplayName("A driver terminated as its halted resource resumes gains no ground for the time it stood")
    fun terminatedAsAHaltedResourceResumes() {
        val m = ksl.simulation.Model("TerminatedOnResume", autoCSVReports = false)
        val lot = object : ksl.modeling.entity.ProcessModel(m, "Lot") {
            val plane = ksl.modeling.spatial.Euclidean2DPlane().also { spatialModel = it }
            val cart = ksl.modeling.spatial.MovableResourceWithQ(this, plane.Point(0.0, 0.0, "A"), ksl.utilities.random.rvariable.ConstantRV(1.0), name = "Cart")
            inner class Driver : Entity() {
                val p = process { seize(cart); driveTo(cart, plane.Point(100.0, 0.0, "B")); delay(50.0) }
            }
            lateinit var driver: Driver
            override fun initialize() {
                driver = Driver()
                activate(driver.p)
                // in the instant the third step is planned, after it
                schedule<Nothing>({ schedule<Nothing>({ cart.halt() }, 0.0, priority = 1000) }, 20.0, priority = 1000)
                schedule<Nothing>({ cart.resumeHalted() }, 35.0)
            }
        }
        lot.cart.stepSize = 10.0
        lot.cart.attachMovementListener(object : FreePathMovementListenerIfc<MovableResource> {
            override fun resumed(vehicle: MovableResource) = lot.driver.terminateProcess()
        })
        m.numberOfReplications = 1
        m.lengthOfReplication = 60.0
        m.simulate()
        assertEquals(20.0, lot.cart.currentLocation.x, 1.0e-9)
        assertEquals(20.0, lot.cart.distanceTravelled, 1.0e-9)
        assertFalse(lot.cart.isTravelling)
        assertFalse(lot.cart.isMoving)
    }

    @Test
    @DisplayName("A journey a listener ends as it begins leaves the resource standing and keeps no one waiting")
    fun aJourneyEndedAsItBegins() {
        val m = ksl.simulation.Model("EndedAsItBegins", autoCSVReports = false)
        var driverWentOn = false
        val lot = object : ksl.modeling.entity.ProcessModel(m, "Lot") {
            val plane = ksl.modeling.spatial.Euclidean2DPlane().also { spatialModel = it }
            val cart = ksl.modeling.spatial.MovableResourceWithQ(this, plane.Point(0.0, 0.0, "A"), ksl.utilities.random.rvariable.ConstantRV(1.0), name = "Cart")
            inner class Driver : Entity() {
                val p = process { driveTo(cart, plane.Point(100.0, 0.0, "B")); driverWentOn = true }
            }
            inner class Holder(val driver: Driver) : Entity() {
                val p = process { seize(cart); waitFor(driver.p) }
            }
            lateinit var holder: Holder
            override fun initialize() {
                holder = Holder(Driver())
                activate(holder.p)
            }
        }
        lot.cart.attachMovementListener(object : FreePathMovementListenerIfc<MovableResource> {
            override fun journeyStarted(vehicle: MovableResource, destination: LocationIfc) = lot.holder.terminateProcess()
        })
        m.numberOfReplications = 1
        m.lengthOfReplication = 60.0
        m.simulate()
        assertTrue(driverWentOn)
        assertFalse(lot.cart.isTravelling)
        assertFalse(lot.cart.isMoving)
        assertEquals(0, lot.cart.numBusy)
    }
}

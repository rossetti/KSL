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

import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.MoverAt
import ksl.modeling.spatial.MoverRegister
import ksl.modeling.entity.ProcessModel
import ksl.modeling.fleet.add
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MoverRegisterTest {

    /**
     * Three carts on a plane: Lead drives from (20,0) to (200,0), Tail from (0,0) to (200,0), both at 10, steps of 5;
     * Parked stays at (0,30).
     */
    private class Road(parent: ModelElement, tag: String = "") : ProcessModel(parent, "Road$tag") {
        val plane = Euclidean2DPlane()

        init {
            spatialModel = plane
        }

        val lead = MovableResource(this, plane.Point(20.0, 0.0, "LeadStart$tag"), ConstantRV(10.0), name = "Lead$tag", stepSize = 5.0)
        val tail = MovableResource(this, plane.Point(0.0, 0.0, "TailStart$tag"), ConstantRV(10.0), name = "Tail$tag", stepSize = 5.0)
        val parked = MovableResource(this, plane.Point(0.0, 30.0, "Bay$tag"), ConstantRV(10.0), name = "Parked$tag")
        val end = plane.Point(200.0, 0.0, "End$tag")
        val register = MoverRegister(this, plane, "Register$tag").also {
            it.add(lead); it.add(tail); it.add(parked)
        }
        var query: (() -> Unit)? = null

        inner class Driver(val cart: MovableResource) : Entity("Driver") {
            val p = process { driveTo(cart, end) }
        }

        override fun initialize() {
            activate(Driver(lead).p)
            activate(Driver(tail).p)
            schedule(this::ask, 1.25)
        }

        @Suppress("UNUSED_PARAMETER")
        private fun ask(e: ksl.simulation.KSLEvent<Nothing>) {
            query?.invoke()
        }
    }

    private fun run(query: (Road) -> Unit): Road {
        val model = Model("RegisterTest", autoCSVReports = false)
        val road = Road(model)
        road.query = { query(road) }
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        model.simulate()
        return road
    }

    @Test
    @DisplayName("Within a radius, members are listed nearest first with their state")
    fun withinListsNearestFirst() {
        var found: List<MoverAt> = emptyList()
        run { r -> found = r.register.within(0.0, 0.0, 50.0) }
        assertEquals(listOf("Tail", "Parked", "Lead"), found.map { it.mover.name })
        val tail = found[0]
        assertEquals(12.5, tail.x, 1.0e-9)
        assertEquals(12.5, tail.distance, 1.0e-9)
        assertTrue(tail.isTravelling)
        assertEquals(10.0, tail.velocity)
        assertEquals(0.0, tail.heading!!, 1.0e-12)
        val parked = found[1]
        assertEquals(0.0, parked.velocity)
        assertEquals(null, parked.heading)
        assertFalse(parked.isTravelling)
    }

    @Test
    @DisplayName("Ahead keeps the members in front of a mover's heading, and a parked mover has nothing ahead")
    fun aheadFollowsTheHeading() {
        var ahead: List<MoverAt> = emptyList()
        var parkedAhead: List<MoverAt> = listOf()
        var neighbors: List<MoverAt> = emptyList()
        run { r ->
            ahead = r.register.ahead(r.tail, 50.0, 45.0)
            parkedAhead = r.register.ahead(r.parked, 100.0, 180.0)
            neighbors = r.register.neighborsOf(r.tail, 50.0)
        }
        assertEquals(listOf("Lead"), ahead.map { it.mover.name })
        assertEquals(20.0, ahead[0].distance, 1.0e-9)
        assertTrue(parkedAhead.isEmpty())
        assertEquals(listOf("Lead", "Parked"), neighbors.map { it.mover.name })
    }

    @Test
    @DisplayName("Two movers at the same step instant see each other in the same place whichever event runs first")
    fun sameInstantPositionsAgree() {
        // both carts step every 0.5; at t = 1.0 each one's step event and the other's coincide
        val fromTail = mutableListOf<Double>()
        val fromLead = mutableListOf<Double>()
        val model = Model("RegisterOrder", autoCSVReports = false)
        val road = Road(model)
        road.lead.addMovementGate("look") { r, _ ->
            if (r.model.time == 1.0) fromLead.add(road.register.within(0.0, 0.0, 1000.0).first { it.mover === road.tail }.x)
            true
        }
        road.tail.addMovementGate("look") { r, _ ->
            if (r.model.time == 1.0) fromTail.add(road.register.within(0.0, 0.0, 1000.0).first { it.mover === road.lead }.x)
            true
        }
        model.numberOfReplications = 1
        model.lengthOfReplication = 5.0
        model.simulate()
        assertEquals(listOf(10.0), fromLead, "the lead sees the tail at 10 at t = 1")
        assertEquals(listOf(30.0), fromTail, "the tail sees the lead at 30 at t = 1")
    }

    @Test
    @DisplayName("A free-path vehicle is registered by its resource")
    fun fleetExtensionRegistersTheResource() {
        val model = Model("RegisterFleet", autoCSVReports = false)
        val road = Road(model)
        val fleet = ksl.modeling.fleet.FreePathFleet(road, road.plane, listOf(road.end), name = "Fleet")
        val van = ksl.modeling.fleet.FreePathVehicle(fleet, "End", ConstantRV(10.0), name = "Van")
        val register = MoverRegister(road, road.plane, "Vans")
        register.add(van)
        assertEquals(listOf(van.resource), register.members)
    }

    @Test
    @DisplayName("Membership is checked: another plane, a duplicate, a bad radius or angle, and changes while running")
    fun misuseThrows() {
        val model = Model("RegisterMisuse", autoCSVReports = false)
        val road = Road(model)
        val other = Road(model, "2")
        assertFalse(road.register.canAdd(other.lead))
        assertThrows<IllegalArgumentException> { road.register.add(other.lead) }
        assertFalse(road.register.canAdd(road.lead))
        assertThrows<IllegalArgumentException> { road.register.add(road.lead) }
        assertThrows<IllegalArgumentException> { road.register.within(0.0, 0.0, -1.0) }
        assertThrows<IllegalArgumentException> { road.register.ahead(road.tail, 1.0, 0.0) }
        assertThrows<IllegalArgumentException> { road.register.ahead(road.tail, 1.0, 181.0) }
        var refused = false
        road.query = {
            refused = !road.register.canAdd(road.parked)
            assertThrows<IllegalStateException> { road.register.remove(road.parked) }
        }
        model.numberOfReplications = 1
        model.lengthOfReplication = 10.0
        model.simulate()
        assertTrue(refused)
        assertTrue(road.register.remove(road.parked))
        assertEquals(listOf("Lead", "Tail"), road.register.members.map { it.name })
    }

    @Test
    @DisplayName("A mover's own speed policy and gate see what is ahead of it")
    fun aheadFromTheMoversOwnCallbacks() {
        val policySaw = mutableListOf<List<String>>()
        val gateSaw = mutableListOf<List<String>>()
        run { r ->
            r.tail.speedPolicy = ksl.modeling.spatial.SpeedPolicyIfc { step ->
                policySaw.add(r.register.ahead(step.vehicle, 50.0, 30.0).map { it.mover.name })
                step.sampledVelocity
            }
            r.tail.addMovementGate("look") { v, _ ->
                gateSaw.add(r.register.ahead(v, 50.0, 30.0).map { it.mover.name })
                true
            }
        }
        assertTrue(policySaw.isNotEmpty() && gateSaw.isNotEmpty())
        assertEquals(listOf("Lead"), policySaw.first(), "Lead is 20 ahead when Tail's policy is first asked")
        assertEquals(listOf("Lead"), gateSaw.first(), "and when its gate is first asked")
    }
}

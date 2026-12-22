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

package ksl.modeling.guidedpath

import ksl.animation.ElementSelector
import ksl.animation.ElementKind
import ksl.animation.CaptureSpec
import ksl.animation.AnimationCapture
import ksl.animation.AnimationEvent
import ksl.animation.JsonLinesAnimationOutput
import ksl.animation.MoveWaypoint
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.MovableResourceWithQ
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  A move over a guide-path network records the intersections it passes through, so a player draws it
 *  along the path rather than along the straight line between its ends; and a network that no guide-path
 *  space draws is defined in the trace, so those intersections have a frame.
 */
class MoveWaypointsTest {

    /**
     *  An L-shaped network: A(0,0) to B(30,0) to C(30,40), and a direct link A to D(0,20). An entity walks
     *  from A to C; another rides a movable resource from A to C; a third walks from A to D.
     */
    private class Walkers(parent: ModelElement) : ProcessModel(parent, "Walkers") {
        val net: GuidedPathNetwork = GuidedPathNetwork.builder("L")
            .intersection("A", x = 0.0, y = 0.0)
            .intersection("B", x = 30.0, y = 0.0)
            .intersection("C", x = 30.0, y = 40.0)
            .intersection("D", x = 0.0, y = 20.0)
            .link("AB", "A", "B", length = 30.0, zoneLength = 10.0)
            .link("BC", "B", "C", length = 40.0, zoneLength = 10.0)
            .link("AD", "A", "D", length = 20.0, zoneLength = 10.0)
            .build()

        init {
            spatialModel = net
        }

        private val a = net.requireLocation("A")
        private val c = net.requireLocation("C")
        private val d = net.requireLocation("D")
        val cart = MovableResourceWithQ(this, a, ConstantRV(10.0), name = "Cart")

        private inner class Walker(private val to: ksl.modeling.spatial.LocationIfc) : Entity() {
            val walk: KSLProcess = process {
                currentLocation = a
                moveTo(to, 10.0)
            }
        }

        private inner class Rider : Entity() {
            val ride: KSLProcess = process {
                currentLocation = a
                val allocation = seize(cart)
                moveWith(cart, c, 10.0)
                release(allocation)
            }
        }

        override fun initialize() {
            activate(Walker(c).walk)
            activate(Walker(d).walk, timeUntilActivation = 1.0)
            activate(Rider().ride, timeUntilActivation = 20.0)
        }
    }

    /** An entity walks between two points of a plane. */
    private class PlaneWalker(parent: ModelElement) : ProcessModel(parent, "PlaneWalker") {
        val plane = Euclidean2DPlane()

        init {
            spatialModel = plane
        }

        private inner class Walker : Entity() {
            val walk: KSLProcess = process {
                currentLocation = plane.Point(0.0, 0.0)
                moveTo(plane.Point(30.0, 40.0), 10.0)
            }
        }

        override fun initialize() {
            activate(Walker().walk)
        }
    }

    /** Captures one replication of the model [build] makes and returns its events. */
    private fun capture(build: (Model) -> Unit): List<AnimationEvent> {
        val model = Model("Waypoints", autoCSVReports = false)
        build(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text)).use { model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }

    private val walkerEvents: List<AnimationEvent> by lazy { capture { Walkers(it) } }

    private fun moveTo(name: String): AnimationEvent.MoveStarted =
        walkerEvents.filterIsInstance<AnimationEvent.MoveStarted>().first { it.toLocationName == name }

    @Test
    fun aMoveOverABentRouteRecordsTheIntersectionsInOrder() {
        val move = moveTo("C")
        assertEquals(listOf(MoveWaypoint(30.0, 0.0, 0.0, "B", 30.0)), move.waypoints)
        assertEquals("L", move.spatialModelName)
    }

    @Test
    fun aStraightMoveRecordsNoWaypoints() {
        assertTrue(moveTo("D").waypoints.isEmpty())
    }

    @Test
    fun moveWithRecordsTheSameWaypointsOnTheRidersAndTheMoversEvents() {
        val rider = walkerEvents.filterIsInstance<AnimationEvent.MoveStarted>().first { it.simTime == 20.0 }
        val mover = walkerEvents.filterIsInstance<AnimationEvent.SpatialElementMoved>().single { it.name == "Cart" }
        assertEquals(listOf(MoveWaypoint(30.0, 0.0, 0.0, "B", 30.0)), rider.waypoints)
        assertEquals(rider.waypoints, mover.waypoints)
        assertEquals("L", mover.spatialModelName)
    }

    @Test
    fun waypointDistancesSumToTheMovesTravelDistance() {
        val move = moveTo("C")
        val lastLeg = 40.0
        assertEquals(move.velocity * move.duration, move.waypoints.last().distance + lastLeg, 1.0e-9)
    }

    @Test
    fun planeMovesHaveNoWaypoints() {
        val events = capture { PlaneWalker(it) }
        val move = events.filterIsInstance<AnimationEvent.MoveStarted>().single()
        assertTrue(move.waypoints.isEmpty())
        // the walker's plane is defined, beside the model's own default plane
        val plane = events.filterIsInstance<AnimationEvent.SpatialModelDefined>()
            .single { it.name == move.spatialModelName }
        assertEquals("Plane", plane.kind)
        assertEquals("WORLD", plane.units)
    }

    @Test
    fun aNetworkWithNoSpaceIsDefinedInTheTrace() {
        val definitions = walkerEvents.filterIsInstance<AnimationEvent.SpatialModelDefined>()
            .filter { it.kind == "GuidedPathNetwork" }
        assertEquals(1, definitions.size)
        assertEquals("L", definitions.single().name)
        assertEquals("WORLD", definitions.single().units)
        // and, being used by no guide-path space, it is a guide path of its own, with no space name
        val path = walkerEvents.filterIsInstance<AnimationEvent.GuidedPathDefined>().single()
        assertEquals("L", path.networkName)
        assertEquals(null, path.spaceName)
    }

    @Test
    fun aNetworkThatASpaceDrawsIsNotDefinedAgain() {
        val events = capture { model ->
            object : ProcessModel(model, "Drawn") {
                val net = GuidedPathNetwork.builder("Drawn")
                    .intersection("A", x = 0.0, y = 0.0).intersection("B", x = 10.0, y = 0.0)
                    .link("AB", "A", "B", length = 10.0, zoneLength = 10.0)
                    .build()
                val sys = GuidedPathTransportSystem(this, net, name = "Sys")
                init {
                    spatialModel = net
                }
            }
        }
        assertEquals(1, events.count { it is AnimationEvent.GuidedPathDefined })
        assertTrue(events.filterIsInstance<AnimationEvent.SpatialModelDefined>().none { it.name == "Drawn" })
    }

    @Test
    fun aWaypointsDistanceIsToTheJunctionBeforeItsOwnLength() {
        val net = GuidedPathNetwork.builder("Wide")
            .intersection("A", x = 0.0, y = 0.0)
            .intersection("B", length = 4.0, x = 30.0, y = 0.0)
            .intersection("C", x = 30.0, y = 40.0)
            .link("AB", "A", "B", length = 30.0, zoneLength = 10.0)
            .link("BC", "B", "C", length = 40.0, zoneLength = 10.0)
            .build()
        val a = net.requireLocation("A")
        val c = net.requireLocation("C")
        val waypoints = net.pathWaypoints(a, c)
        assertEquals(listOf("B" to 30.0), waypoints.map { (p, d) -> p.name to d })
        assertEquals(74.0, net.distance(a, c), 1.0e-9)
    }

    @Test
    fun aNetworkWhoseSpaceIsLeftOutOfTheCaptureIsDefinedInstead() {
        val model = Model("Excluded", autoCSVReports = false)
        object : ProcessModel(model, "Drawn") {
            val net = GuidedPathNetwork.builder("Drawn")
                .intersection("A", x = 0.0, y = 0.0).intersection("B", x = 10.0, y = 0.0)
                .link("AB", "A", "B", length = 10.0, zoneLength = 10.0)
                .build()
            val sys = GuidedPathTransportSystem(this, net, name = "Sys")
            init {
                spatialModel = net
            }
        }
        model.numberOfReplications = 1
        model.lengthOfReplication = 10.0
        val text = StringWriter()
        val spec = CaptureSpec(exclude = listOf(ElementSelector(ElementKind.GUIDED_PATH, "Sys")))
        AnimationCapture(model, JsonLinesAnimationOutput(text), captureSpec = spec).use { model.simulate() }
        val events = text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
        assertTrue(events.none { it is AnimationEvent.GuidedPathDefined })
        assertEquals(1, events.filterIsInstance<AnimationEvent.SpatialModelDefined>().count { it.name == "Drawn" })
    }
}

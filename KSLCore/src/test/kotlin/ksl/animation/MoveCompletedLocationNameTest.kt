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

package ksl.animation

import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.fleet.FreePathFleet
import ksl.modeling.fleet.FreePathVehicle
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.MovableResource
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A completed move names the location it reached, as its start names it, and never a point part way along a leg. */
class MoveCompletedLocationNameTest {

    private fun capture(window: CaptureWindow? = null, length: Double = 50.0, build: (Model) -> Unit): List<AnimationEvent> {
        val model = Model("MoveNames", autoCSVReports = false)
        build(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = length
        val text = StringWriter()
        AnimationCapture(
            model, JsonLinesAnimationOutput(text), capturedReplications = null,
            captureSpec = CaptureSpec(captureWindow = window)
        ).use { model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }

    /** An entity walks from A to B on a plane. */
    private class Walk(parent: ModelElement) : ProcessModel(parent, "Walk") {
        val plane = Euclidean2DPlane()
        val a = plane.Point(0.0, 0.0, "A")
        val b = plane.Point(30.0, 40.0, "B")

        init {
            spatialModel = plane
        }

        private inner class Walker : Entity() {
            val walk: KSLProcess = process {
                currentLocation = a
                moveTo(b, 10.0)
                delay(1000.0)
            }
        }

        override fun initialize() {
            activate(Walker().walk)
        }
    }

    /** A free-path vehicle carries a load from Depot to Press. */
    private class Yard(parent: ModelElement) : ProcessModel(parent, "Yard") {
        val plane = Euclidean2DPlane()
        val places = listOf(plane.Point(0.0, 0.0, "Depot"), plane.Point(100.0, 0.0, "Press"))

        init {
            spatialModel = plane
        }

        val fleet = FreePathFleet(this, plane, places, name = "Fleet")
        val cart = FreePathVehicle(fleet, "Depot", ConstantRV(10.0), name = "Cart")

        private inner class Load : Entity() {
            val p: KSLProcess = process {
                currentLocation = fleet.space.requireLocation("Depot")
                transportByFleet(fleet, "Press", origin = "Depot")
            }
        }

        override fun initialize() {
            activate(Load().p)
        }
    }

    /** A cart driven from A toward B at 10 a unit of time, in steps of 10, halted at 4.5, part way along the leg. */
    private class Halted(parent: ModelElement) : ProcessModel(parent, "Halted") {
        val plane = Euclidean2DPlane()
        val a = plane.Point(0.0, 0.0, "A")
        val b = plane.Point(100.0, 0.0, "B")

        init {
            spatialModel = plane
        }

        val cart = MovableResource(this, a, ConstantRV(10.0), name = "Cart", stepSize = 10.0)

        private inner class Driver : Entity("Driver") {
            val p = process {
                driveTo(cart, b)
            }
        }

        override fun initialize() {
            activate(Driver().p)
            schedule(this::stop, 4.5)
        }

        @Suppress("UNUSED_PARAMETER")
        private fun stop(e: KSLEvent<Nothing>) {
            cart.halt()
        }
    }

    /**
     * A cart driven from A toward B in steps of 10 and halted at 4.5, part way along the leg; at 10 an entity at
     * the halt point seizes it and rides it back to A.
     */
    private class HaltThenRide(parent: ModelElement) : ProcessModel(parent, "HaltThenRide") {
        val plane = Euclidean2DPlane()
        val a = plane.Point(0.0, 0.0, "A")
        val b = plane.Point(100.0, 0.0, "B")

        init {
            spatialModel = plane
        }

        val cart = ksl.modeling.spatial.MovableResourceWithQ(this, a, ConstantRV(10.0), name = "Cart").apply { stepSize = 10.0 }

        private inner class Driver : Entity("Driver") {
            val p = process { driveTo(cart, b) }
        }

        private inner class Rider : Entity("Rider") {
            val p = process {
                currentLocation = cart.currentLocation
                val allocation = seize(cart)
                moveWith(cart, a, 10.0)
                release(allocation)
            }
        }

        override fun initialize() {
            activate(Driver().p)
            schedule(this::stop, 4.5)
            activate(Rider().p, timeUntilActivation = 10.0)
        }

        @Suppress("UNUSED_PARAMETER")
        private fun stop(e: KSLEvent<Nothing>) {
            cart.halt()
        }
    }

    /** An entity moves between named places of a table of distances, which has no coordinates. */
    private class Distances(parent: ModelElement) : ProcessModel(parent, "Distances") {
        val dm = DistancesModel()
        val a = dm.Location("A")
        val b = dm.Location("B")

        init {
            dm.addDistance(a, b, 10.0, symmetric = true)
            spatialModel = dm
        }

        private inner class Walker : Entity() {
            val walk: KSLProcess = process {
                currentLocation = a
                moveTo(b, 10.0)
                delay(1000.0)
            }
        }

        override fun initialize() {
            activate(Walker().walk)
        }
    }

    @Test
    @DisplayName("An entity's completed move names the location its start names")
    fun entityMoveNamesItsEnd() {
        val events = capture { Walk(it) }
        val started = events.filterIsInstance<AnimationEvent.MoveStarted>().single()
        val completed = events.filterIsInstance<AnimationEvent.MoveCompleted>().single()
        assertEquals("B", started.toLocationName)
        assertEquals(started.toLocationName, completed.toLocationName)
    }

    @Test
    @DisplayName("A free-path vehicle's completed moves name the location its last leg was heading for")
    fun vehicleMovesNameTheirEnd() {
        val events = capture { Yard(it) }
        val body = "Cart:Body"
        val legs = events.filterIsInstance<AnimationEvent.SpatialElementMoved>().filter { it.name == body }
        val completed = events.filterIsInstance<AnimationEvent.SpatialElementMoveCompleted>().filter { it.name == body }
        assertTrue(completed.isNotEmpty())
        val placeNames = setOf("Depot", "Press")
        for (c in completed) {
            assertTrue(c.toLocationName in placeNames, "a completed move names a place: ${c.toLocationName}")
            val leg = legs.last { it.simTime <= c.simTime }
            assertEquals(leg.toLocationName, c.toLocationName)
        }
    }

    @Test
    @DisplayName("A halt part way along a leg names no location, now and in a later window's keyframe")
    fun haltNamesNoLocation() {
        val events = capture { Halted(it) }
        val halt = events.filterIsInstance<AnimationEvent.SpatialElementMoveCompleted>().single { it.name == "Cart" }
        assertEquals(4.5, halt.simTime)
        assertEquals(45.0, halt.toX, 1e-9)
        assertNull(halt.toLocationName)
        val windowed = capture(window = CaptureWindow(10.0, 50.0)) { Halted(it) }
        val rest = windowed.filterIsInstance<AnimationEvent.SpatialElementMoveCompleted>().single { it.name == "Cart" }
        assertEquals(10.0, rest.simTime)
        assertEquals(45.0, rest.toX, 1e-9)
        assertNull(rest.toLocationName)
    }

    /** An entity that never moves waits in a delay, at its spatial model's default location. */
    private class Waiter(parent: ModelElement, val distances: Boolean) : ProcessModel(parent, "Waiter") {
        init {
            if (distances) {
                val dm = DistancesModel()
                dm.addDistance(dm.Location("A"), dm.Location("B"), 10.0, symmetric = true)
                spatialModel = dm
            }
        }

        private inner class Sitter : Entity() {
            val sit: KSLProcess = process { delay(1000.0) }
        }

        override fun initialize() {
            activate(Sitter().sit)
        }
    }

    @Test
    @DisplayName("A move that starts from a halt point names no starting location")
    fun aMoveFromAHaltPointNamesNoStart() {
        val events = capture { HaltThenRide(it) }
        val ride = events.filterIsInstance<AnimationEvent.MoveStarted>().single()
        assertEquals(45.0, ride.fromX, 1e-9)
        assertNull(ride.fromLocationName)
        assertEquals("A", ride.toLocationName)
        val cartBack = events.filterIsInstance<AnimationEvent.SpatialElementMoved>().last { it.name == "Cart" }
        assertEquals(45.0, cartBack.fromX, 1e-9)
        assertNull(cartBack.fromLocationName)
    }

    @Test
    @DisplayName("A window's keyframe never names a spatial model's default location")
    fun keyframeLeavesTheDefaultLocationUnnamed() {
        val plane = capture(window = CaptureWindow(10.0, 50.0)) { Waiter(it, distances = false) }
            .filterIsInstance<AnimationEvent.MoveCompleted>()
        assertTrue(plane.isNotEmpty() && plane.all { it.toLocationName == null }, "the rest has its coordinates but no name")
        val table = capture(window = CaptureWindow(10.0, 50.0)) { Waiter(it, distances = true) }
            .filterIsInstance<AnimationEvent.MoveCompleted>()
        assertTrue(table.isEmpty(), "a rest with neither coordinates nor a name is not written")
    }

    @Test
    @DisplayName("A window's keyframe writes an entity at rest at a named place without coordinates, naming it")
    fun keyframeNamesARestWithoutCoordinates() {
        val events = capture(window = CaptureWindow(10.0, 50.0)) { Distances(it) }
        val rest = events.filterIsInstance<AnimationEvent.MoveCompleted>().single { it.simTime == 10.0 }
        assertEquals("B", rest.toLocationName)
        assertTrue(rest.toX.isNaN() && rest.toY.isNaN())
    }
}

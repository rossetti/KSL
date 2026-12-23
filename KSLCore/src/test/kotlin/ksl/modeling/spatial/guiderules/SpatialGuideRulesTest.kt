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

package ksl.modeling.spatial.guiderules

import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import ksl.animation.AnimationCapture
import ksl.animation.AnimationEvent
import ksl.animation.GeoPoint
import ksl.animation.JsonLinesAnimationOutput
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.FreePathVelocitySampling
import ksl.modeling.spatial.GreatCircleBasedSpatialModel
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.RectangularGridSpatialModel2D
import ksl.modeling.spatial.SpatialModel
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.UniformRV
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.DisplayName

/**
 *  Rules stated in the spatial guide (`ksl-spatial.md`, "...pick a spatial model"): an animation trace
 *  defines each spatial model a move is made in, with the units the guide's table gives, and each move
 *  names its model; a grid also gives its frame with y running downward, and a great-circle move gives
 *  latitude and longitude in place of x and y.
 *
 *  And ("...interrupt or redirect a move"): `driveTo` draws a random velocity once per journey and
 *  keeps it through a halt and its resume; a redirection draws again; `PER_STEP` draws per step; and
 *  reading `currentVelocity` draws nothing.
 */
class SpatialGuideRulesTest {

    /** One entity moves once, from [from] to [to], in [space]. */
    private class OneMove(
        parent: ModelElement,
        space: SpatialModel,
        private val from: LocationIfc,
        private val to: LocationIfc
    ) : ProcessModel(parent, "OneMove") {
        init {
            spatialModel = space
        }

        private inner class Mover : Entity() {
            val p: KSLProcess = process {
                currentLocation = from
                moveTo(to, 1.0)
            }
        }

        override fun initialize() {
            activate(Mover().p)
        }
    }

    private class Captured(val events: List<AnimationEvent>) {
        val move: AnimationEvent.MoveStarted = events.filterIsInstance<AnimationEvent.MoveStarted>().single()
        val definition: AnimationEvent.SpatialModelDefined =
            events.filterIsInstance<AnimationEvent.SpatialModelDefined>().single { it.name == move.spatialModelName }
    }

    private fun capture(space: SpatialModel, from: LocationIfc, to: LocationIfc): Captured {
        val model = Model("SpatialGuideRules", autoCSVReports = false)
        OneMove(model, space, from, to)
        model.numberOfReplications = 1
        model.lengthOfReplication = 10_000.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text)).use { model.simulate() }
        return Captured(
            text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
        )
    }

    @Test
    fun aDistancesModelIsDefinedByNames() {
        val dm = DistancesModel()
        val a = dm.Location("A")
        val b = dm.Location("B")
        dm.addDistance(a, b, distance = 12.0, symmetric = true)
        val c = capture(dm, a, b)
        assertEquals("Distances", c.definition.kind)
        assertEquals("NAMES", c.definition.units)
        assertEquals("A", c.move.fromLocationName)
    }

    @Test
    fun aPlaneIsDefinedInWorldUnits() {
        val plane = Euclidean2DPlane()
        val c = capture(plane, plane.Point(0.0, 0.0), plane.Point(3.0, 4.0))
        assertEquals("Plane", c.definition.kind)
        assertEquals("WORLD", c.definition.units)
    }

    @Test
    fun aGridGivesItsFrameWithYDown() {
        val grid = RectangularGridSpatialModel2D(width = 40.0, height = 30.0, numRows = 3, numCols = 4)
        val c = capture(grid, grid.GridPoint(5.0, 5.0), grid.GridPoint(35.0, 25.0))
        assertEquals("RectangularGrid", c.definition.kind)
        assertEquals("WORLD", c.definition.units)
        assertTrue(c.definition.yDown)
        assertEquals(listOf(3, 4), listOf(c.definition.rows, c.definition.cols))
        assertEquals(listOf(10.0, 10.0, 0.0, 0.0), listOf(c.definition.cellWidth, c.definition.cellHeight, c.definition.originX, c.definition.originY))
    }

    @Test
    fun aGreatCircleMoveGivesLatitudeAndLongitude() {
        val earth = GreatCircleBasedSpatialModel()
        val c = capture(earth, earth.GPSCoordinate(36.0, -94.0), earth.GPSCoordinate(35.0, -92.0))
        assertEquals("GreatCircle", c.definition.kind)
        assertEquals("DEGREES", c.definition.units)
        assertTrue(c.move.fromX.isNaN() && c.move.fromY.isNaN())
        assertEquals(GeoPoint(36.0, -94.0), c.move.fromGeo)
        assertEquals(GeoPoint(35.0, -92.0), c.move.toGeo)
    }

    /** A cart driven from A, (0, 0), to B, (100, 0), with a velocity Uniform(5, 15) on stream 7. */
    private class Drive(
        parent: ModelElement,
        sampling: FreePathVelocitySampling,
        private val haltAt: Double? = null,
        private val redirectAt: Double? = null,
        private val readAt: Double? = null,
        private val resumeFromOutsideAt: Double? = null
    ) : ProcessModel(parent, "Drive") {
        val plane = Euclidean2DPlane()

        init {
            spatialModel = plane
        }

        val a = plane.Point(0.0, 0.0, "A")
        val b = plane.Point(100.0, 0.0, "B")
        val c = plane.Point(0.0, 100.0, "C")
        val cart = MovableResource(this, a, UniformRV(5.0, 15.0, 7), name = "Cart", stepSize = 10.0)
        var read = Double.NaN
        var movingWhenRead = false
        var arrivedAt = Double.NaN

        init {
            cart.velocitySampling = sampling
        }

        private inner class Driver : Entity() {
            val p: KSLProcess = process {
                if (!driveTo(cart, b)) {
                    // resumed by someone else: this driver walks away
                    if (resumeFromOutsideAt != null) return@process
                    cart.resumeHalted()
                    driveTo(cart, b)
                }
                arrivedAt = time
            }
        }

        private inner class Redirect : Entity() {
            val p: KSLProcess = process {
                driveTo(cart, c)
            }
        }

        override fun initialize() {
            activate(Driver().p)
            haltAt?.let { t -> schedule<Nothing>({ cart.halt() }, t) }
            redirectAt?.let { activate(Redirect().p, it) }
            resumeFromOutsideAt?.let { t -> schedule<Nothing>({ cart.resumeHalted() }, t) }
            readAt?.let { t -> schedule<Nothing>({ read = cart.currentVelocity; movingWhenRead = cart.isMoving }, t) }
        }
    }

    private fun drive(
        sampling: FreePathVelocitySampling = FreePathVelocitySampling.PER_MOVE,
        haltAt: Double? = null,
        redirectAt: Double? = null,
        readAt: Double? = null,
        resumeFromOutsideAt: Double? = null
    ): Drive {
        val model = Model("SpatialGuideRules", autoCSVReports = false)
        val d = Drive(model, sampling, haltAt, redirectAt, readAt, resumeFromOutsideAt)
        model.numberOfReplications = 1
        model.lengthOfReplication = 1000.0
        model.simulate()
        return d
    }

    private fun draws(n: Int): List<Double> {
        val rv = UniformRV(5.0, 15.0, 7)
        rv.resetStartStream()
        return List(n) { rv.value }
    }

    @Test
    fun aJourneyResumedReadsAsMovingAgain() {
        // halted at 3, resumed at 4 by an event rather than by a new journey, read at 5
        val d = drive(haltAt = 3.0, resumeFromOutsideAt = 4.0, readAt = 5.0)
        assertTrue(d.movingWhenRead)
    }

    @Test
    fun aJourneyKeepsItsVelocityThroughAHaltAndItsResume() {
        val d = drive(haltAt = 3.0)
        assertEquals(100.0 / draws(1)[0], d.arrivedAt, 1.0e-9)
        assertEquals(d.arrivedAt, d.cart.operatingTime, 1.0e-9)
    }

    @Test
    fun aRedirectionDrawsAgain() {
        // at velocities of 5 or more a 10-ft step lasts at most 2, so by time 5 the new leg is under way
        val d = drive(redirectAt = 1.0, readAt = 5.0)
        assertEquals(draws(2)[1], d.read, 0.0)
    }

    @Test
    fun perStepSamplingDrawsForEveryStep() {
        val d = drive(FreePathVelocitySampling.PER_STEP)
        assertEquals(draws(10).sumOf { 10.0 / it }, d.arrivedAt, 1.0e-9)
    }

    @Test
    fun readingTheVelocityDrawsNothing() {
        val d = drive(readAt = 0.0)
        assertEquals(draws(1)[0], d.read, 0.0)
        assertEquals(100.0 / draws(1)[0], d.arrivedAt, 1.0e-9)
    }

    /**
     *  Rules stated in "...watch a free-path vehicle move" and "...interrupt or redirect a move": a callback
     *  may not command a vehicle, the same command from an event scheduled with no delay works, and a
     *  gate's refusal names the gate.
     */
    @Test
    @DisplayName("A halted listener resumes its resource from a zero-delay event, and the journey completes")
    fun zeroDelayEventFromAListenerWorks() {
        val yard = ksl.modeling.spatial.hooks.FreePathHookYard.run { y ->
            var refused = false
            y.cart.addMovementGate("once") { _, _ -> if (refused) true else { refused = true; false } }
            y.cart.attachMovementListener(object : ksl.modeling.spatial.FreePathMovementListenerIfc<MovableResource> {
                override fun halted(vehicle: MovableResource, at: LocationIfc, gateName: String?) {
                    assertEquals("once", gateName)
                    y.soon { vehicle.resumeHalted() }
                }
            })
        }
        assertEquals(listOf(false), yard.outcomes)
        assertEquals("B", yard.cart.currentLocation.name)
    }

    /** Rule stated in "...ask where a resource is right now": reading the exact position makes no location. */
    @Test
    @DisplayName("Reading the exact position at every step makes no location")
    fun planarPositionMakesNoLocation() {
        fun placedNames(read: Boolean): List<String> {
            val names = mutableListOf<String>()
            ksl.modeling.spatial.hooks.FreePathHookYard.run { y ->
                y.cart.attachMovementListener(object : ksl.modeling.spatial.FreePathMovementListenerIfc<MovableResource> {
                    override fun stepCompleted(vehicle: MovableResource, at: LocationIfc) {
                        if (read) repeat(3) { vehicle.planarPositionNow }
                        names.add(at.name)
                    }
                })
            }
            return names
        }
        assertEquals(placedNames(read = false), placedNames(read = true), "the same points, with the same default names")
    }
}

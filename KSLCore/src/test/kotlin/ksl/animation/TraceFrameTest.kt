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

import ksl.modeling.agent.AgentLike
import ksl.modeling.agent.AgentModel
import ksl.modeling.agent.Cell
import ksl.modeling.agent.ContinuousProjection
import ksl.modeling.agent.GridProjection
import ksl.modeling.agent.Point2D
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.fleet.FreePathFleet
import ksl.modeling.fleet.FreePathVehicle
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.GreatCircleBasedSpatialModel
import ksl.modeling.spatial.RectangularGridSpatialModel2D
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 *  A trace says what its coordinates are: the units of each agent space, the frame of each spatial
 *  model a move is made in (a rectangular grid's cell size, origin and downward y), the spatial model of
 *  each move, and the latitude and longitude of a great-circle move.
 */
class TraceFrameTest {

    /** Captures the model [build] makes over [reps] replications and returns the trace's events. */
    private fun capture(
        reps: Int = 1,
        window: CaptureWindow? = null,
        build: (Model) -> Unit
    ): List<AnimationEvent> {
        val model = Model("TraceFrame", autoCSVReports = false)
        build(model)
        model.numberOfReplications = reps
        model.lengthOfReplication = 50.0
        val text = StringWriter()
        AnimationCapture(
            model, JsonLinesAnimationOutput(text), capturedReplications = null,
            captureSpec = CaptureSpec(captureWindow = window)
        ).use { model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }

    /** One agent on a grid and one on a continuous floor. */
    private class Spaces(parent: ModelElement) : AgentModel(parent, "Spaces") {
        val ctx: Context<AgentLike> = Context("agents")
        val grid: GridProjection<AgentLike> = GridProjection(ctx, columns = 8, rows = 6, name = "Grid")
        val floor: ContinuousProjection<AgentLike> = ContinuousProjection(ctx, 0.0..40.0, 0.0..30.0, name = "Floor")
        val a = Agent("a")

        override fun initialize() {
            super.initialize()
            ctx.add(a)
            grid.placeAt(a, Cell(1, 1))
            floor.placeAt(a, Point2D(5.0, 5.0))
        }
    }

    /** An entity walks across a 100 by 50 grid of 5 rows and 10 columns whose corner is at (10, 20). */
    private class GridWalk(parent: ModelElement) : ProcessModel(parent, "GridWalk") {
        val grid = RectangularGridSpatialModel2D(
            width = 100.0, height = 50.0, numRows = 5, numCols = 10, upperX = 10.0, upperY = 20.0
        )

        init {
            spatialModel = grid
            grid.name = "Shop"
        }

        private inner class Walker : Entity() {
            val walk: KSLProcess = process {
                currentLocation = grid.GridPoint(15.0, 25.0)
                moveTo(grid.GridPoint(95.0, 65.0), 10.0)
            }
        }

        override fun initialize() {
            activate(Walker().walk)
        }
    }

    /** An entity travels from Fayetteville to Little Rock. */
    private class Trip(parent: ModelElement) : ProcessModel(parent, "Trip") {
        val earth = GreatCircleBasedSpatialModel()

        init {
            spatialModel = earth
        }

        val fayetteville = earth.GPSCoordinate(36.0626, -94.1574, "Fayetteville")
        val littleRock = earth.GPSCoordinate(34.7465, -92.2896, "LittleRock")

        private inner class Traveller : Entity() {
            val trip: KSLProcess = process {
                currentLocation = fayetteville
                moveTo(littleRock, 100.0)
                delay(1000.0) // stays at Little Rock, alive, past any window
            }
        }

        override fun initialize() {
            activate(Traveller().trip)
        }
    }

    /** A free-path vehicle carries a load across a plane. */
    private class Yard(parent: ModelElement) : ProcessModel(parent, "Yard") {
        val plane = Euclidean2DPlane()
        val places = listOf(plane.Point(0.0, 0.0, "Depot"), plane.Point(100.0, 0.0, "Press"))

        init {
            spatialModel = plane
            plane.name = "YardFloor"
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

    @Test
    fun agentSpacesStateTheirUnits() {
        for (window in listOf(null, CaptureWindow(5.0, 50.0))) {
            val spaces = capture(window = window) { Spaces(it) }.filterIsInstance<AnimationEvent.SpaceDefined>()
            assertEquals(SpaceUnits.CELLS, spaces.single { it.name == "Grid" }.units, "window $window")
            assertEquals(SpaceUnits.WORLD, spaces.single { it.name == "Floor" }.units, "window $window")
        }
    }

    @Test
    fun aRectangularGridIsDefinedOncePerReplication() {
        val events = capture(reps = 2) { GridWalk(it) }
        val grids = events.filterIsInstance<AnimationEvent.SpatialModelDefined>().filter { it.name == "Shop" }
        assertEquals(2, grids.size)
        val expected = AnimationEvent.SpatialModelDefined(
            0.0, "Shop", "RectangularGrid", SpaceUnits.WORLD, yDown = true, rows = 5, cols = 10,
            cellWidth = 10.0, cellHeight = 10.0, originX = 10.0, originY = 20.0, width = 100.0, height = 50.0
        )
        assertTrue(grids.all { it == expected })
        // each definition follows its replication's start and comes before its moves
        val starts = events.indices.filter { events[it] is AnimationEvent.ReplicationStarted }
        val defs = events.indices.filter { (events[it] as? AnimationEvent.SpatialModelDefined)?.name == "Shop" }
        val moves = events.indices.filter { events[it] is AnimationEvent.MoveStarted }
        for (r in 0..1) assertTrue(starts[r] < defs[r] && defs[r] < moves[r])
    }

    @Test
    fun everyMoveNamesItsSpatialModel() {
        val events = capture { GridWalk(it) }
        val started = events.filterIsInstance<AnimationEvent.MoveStarted>().single()
        val completed = events.filterIsInstance<AnimationEvent.MoveCompleted>().single()
        assertEquals("Shop", started.spatialModelName)
        assertEquals("Shop", completed.spatialModelName)
        assertNull(started.fromGeo)
        assertNull(completed.toGeo)
    }

    @Test
    fun aGreatCircleMoveCarriesLatitudeAndLongitude() {
        val events = capture { Trip(it) }
        val started = events.filterIsInstance<AnimationEvent.MoveStarted>().single()
        val completed = events.filterIsInstance<AnimationEvent.MoveCompleted>().single()
        assertEquals(GeoPoint(36.0626, -94.1574), started.fromGeo)
        assertEquals(GeoPoint(34.7465, -92.2896), started.toGeo)
        assertEquals(GeoPoint(34.7465, -92.2896), completed.toGeo)
        assertTrue(started.fromX.isNaN() && started.toY.isNaN())
        val earth = events.filterIsInstance<AnimationEvent.SpatialModelDefined>()
            .single { it.name == started.spatialModelName }
        assertEquals("GreatCircle", earth.kind)
        assertEquals(SpaceUnits.DEGREES, earth.units)
    }

    @Test
    fun aFreePathFleetsBodyMovesNameTheirSpace() {
        val events = capture { Yard(it) }
        // the vehicle is drawn by its body, a movable resource named for it
        val moved = events.filterIsInstance<AnimationEvent.SpatialElementMoved>().filter { it.name == "Cart:Body" }
        val completed = events.filterIsInstance<AnimationEvent.SpatialElementMoveCompleted>().filter { it.name == "Cart:Body" }
        assertTrue(moved.isNotEmpty() && completed.isNotEmpty())
        assertTrue(moved.all { it.spatialModelName == "YardFloor" })
        assertTrue(completed.all { it.spatialModelName == "YardFloor" })
    }

    @Test
    fun aWindowedCaptureRestatesTheSpatialModelsAtItsStart() {
        val events = capture(window = CaptureWindow(2.0, 50.0)) { GridWalk(it) }
        val grids = events.filterIsInstance<AnimationEvent.SpatialModelDefined>().filter { it.name == "Shop" }
        assertEquals(listOf(2.0), grids.map { it.simTime })
    }

    @Test
    fun aWindowedCaptureRestatesAGreatCirclePositionAtRest() {
        // the traveller arrives long before the window opens, so the keyframe places it at rest
        val events = capture(window = CaptureWindow(40.0, 50.0)) { Trip(it) }
        val atRest = events.filterIsInstance<AnimationEvent.MoveCompleted>().filter { it.simTime == 40.0 }
        assertEquals(listOf(GeoPoint(34.7465, -92.2896)), atRest.map { it.toGeo })
    }
}

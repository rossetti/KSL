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

import ksl.animation.AnimationCapture
import ksl.animation.AnimationEvent
import ksl.animation.GeoPoint
import ksl.animation.JsonLinesAnimationOutput
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.GreatCircleBasedSpatialModel
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.RectangularGridSpatialModel2D
import ksl.modeling.spatial.SpatialModel
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  Rules stated in the spatial guide (`ksl-spatial.md`, "...pick a spatial model"): an animation trace
 *  defines each spatial model a move is made in, with the units the guide's table gives, and each move
 *  names its model; a grid also gives its frame with y running downward, and a great-circle move gives
 *  latitude and longitude in place of x and y.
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
}

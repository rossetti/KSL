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

package ksl.modeling.spatial

import ksl.simulation.Model
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 *  A rectangular grid finds the cell holding a point, measured from the grid's own upper-left corner,
 *  and tracks an element as it moves between cells.
 */
class RectangularGridSpatialModel2DTest {

    /** 100 wide and 50 high, 5 rows of 10 columns of 10-by-10 cells, with its corner at (10, 20). */
    private fun grid() = RectangularGridSpatialModel2D(
        width = 100.0, height = 50.0, numRows = 5, numCols = 10, upperX = 10.0, upperY = 20.0
    )

    @Test
    fun cellOfAPointIsMeasuredFromTheGridsCorner() {
        val g = grid()
        assertSame(g.cell(0, 0), g.cell(15.0, 25.0))
        assertSame(g.cell(2, 3), g.cell(45.0, 41.0))
        assertSame(g.cell(4, 9), g.cell(105.0, 65.0))
    }

    @Test
    fun aPointOnTheRightOrBottomEdgeIsInTheLastCell() {
        val g = grid()
        assertSame(g.cell(4, 9), g.cell(110.0, 70.0))
        assertSame(g.cell(0, 9), g.cell(110.0, 20.0))
        assertSame(g.cell(4, 0), g.cell(10.0, 70.0))
    }

    @Test
    fun aPointOutsideTheGridHasNoCell() {
        val g = grid()
        assertNull(g.cell(5.0, 25.0))
        assertNull(g.cell(15.0, 75.0))
    }

    @Test
    fun anElementMovedInsideTheGridChangesCell() {
        val g = RectangularGridSpatialModel2D(width = 100.0, height = 50.0, numRows = 5, numCols = 10)
        val model = Model("GridMove", autoCSVReports = false)
        model.spatialModel = g
        val element = SpatialElement(model, g.GridPoint(5.0, 5.0), "E")
        g.track(element)
        assertEquals(1, g.numElementsInCell(element))
        assertSame(g.cell(0, 0), g.cell(element))
        element.currentLocation = g.GridPoint(55.0, 25.0)
        assertSame(g.cell(2, 5), g.cell(element))
        assertEquals(0, g.cell(0, 0)!!.numSpatialElements)
        assertEquals(1, g.cell(2, 5)!!.numSpatialElements)
    }

    @Test
    fun anUntrackedElementThatMovesIsInNoCell() {
        val g = RectangularGridSpatialModel2D(width = 100.0, height = 50.0, numRows = 5, numCols = 10)
        val model = Model("GridUntracked", autoCSVReports = false)
        model.spatialModel = g
        val element = SpatialElement(model, g.GridPoint(5.0, 5.0), "E")
        element.currentLocation = g.GridPoint(55.0, 25.0)
        assertEquals(0, g.cells.sumOf { it.numSpatialElements })
    }

    @Test
    fun theGridReportsItsDimensions() {
        val g = grid()
        assertEquals(5, g.numRows)
        assertEquals(10, g.numCols)
        assertEquals(10.0, g.cellWidth)
        assertEquals(10.0, g.cellHeight)
        assertEquals(10.0, g.upperX)
        assertEquals(20.0, g.upperY)
        assertEquals(100.0, g.width)
        assertEquals(50.0, g.height)
    }

    @Test
    fun anElementTrackedTwiceIsInItsCellOnce() {
        val g = RectangularGridSpatialModel2D(width = 100.0, height = 50.0, numRows = 5, numCols = 10)
        val model = Model("GridTrackTwice", autoCSVReports = false)
        model.spatialModel = g
        val element = SpatialElement(model, g.GridPoint(5.0, 5.0), "E")
        g.track(element)
        g.track(element)
        assertEquals(1, g.numElementsInCell(element))
        element.currentLocation = g.GridPoint(55.0, 25.0)
        assertEquals(0, g.cell(0, 0)!!.numSpatialElements)
    }
}

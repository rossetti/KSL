/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.app.animation.layout

import kotlinx.serialization.Serializable
import ksl.modeling.agent.GridGeometrySpec

/**
 * A layout's copy of a grid's obstacles and costs, keyed to the space it overlays by [spaceName], so the grid
 * can be drawn. The trace does not report obstacles, so the copy is filled from the model's inventory (see
 * [fromSpec]) or drawn by hand in the editor. It is drawing only: a model is never built from it.
 *
 * The file keys are those of the model's own grid description, so a layout written before reads the same.
 * [movementRule], [allowCornerCutting] and [torus] decide how routes are found rather than what is drawn; they
 * are kept so a layout that holds them writes them back unchanged.
 *
 * [originX], [originY] and [cellSize] place the grid in the space's world coordinates. When null, the
 * renderer derives them from the named space's bounds.
 */
@Serializable
data class GridGeometry(
    val spaceName: String,
    val cols: Int,
    val rows: Int,
    val torus: Boolean = false,
    val movementRule: String = "MOORE",
    val allowCornerCutting: Boolean = false,
    val blockedCells: List<GridCell> = emptyList(),
    val cellCosts: List<GridCellCost> = emptyList(),
    val originX: Double? = null,
    val originY: Double? = null,
    val cellSize: Double? = null,
) {
    companion object {
        /** The drawable copy of the grid description [spec] that a model reports. */
        fun fromSpec(spec: GridGeometrySpec): GridGeometry = GridGeometry(
            spaceName = spec.spaceName,
            cols = spec.cols,
            rows = spec.rows,
            torus = spec.torus,
            movementRule = spec.movementRule.name,
            allowCornerCutting = spec.allowCornerCutting,
            blockedCells = spec.blockedCells.map { GridCell(it.col, it.row) },
            cellCosts = spec.cellCosts.map { GridCellCost(it.col, it.row, it.cost) },
            originX = spec.originX,
            originY = spec.originY,
            cellSize = spec.cellSize,
        )
    }
}

/** One cell of a grid, by column and row. */
@Serializable
data class GridCell(val col: Int, val row: Int)

/** A cell that is passable but costs [cost] to cross: ground a route avoids when a cheaper way exists. */
@Serializable
data class GridCellCost(val col: Int, val row: Int, val cost: Double)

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

/**
 * The browser player's declaration of a layout's grid overlay: **the part of it that gets drawn**.
 *
 * The suite's own declaration (GridGeometry.kt in KSLApp, same package and names) also keeps the movement rule,
 * corner cutting and the torus, which decide how a route is found rather than what a reader sees; the layout
 * codec's `ignoreUnknownKeys` skips them here. What is declared is which cells are blocked, which cost more to
 * cross, and how a cell maps to the world. The scene builder is one source file compiled against either
 * declaration, so it sees the same members both ways. `LayoutReaderConformanceTest` guards the pair.
 */
@Serializable
data class GridGeometry(
    val spaceName: String,
    val cols: Int,
    val rows: Int,
    val blockedCells: List<GridCell> = emptyList(),
    /** Cells that cost more to cross than the default of 1.0: slow ground, not walls. */
    val cellCosts: List<GridCellCost> = emptyList(),
    /** Where the grid's (0,0) cell sits in world coordinates; null lets the drawn space decide. */
    val originX: Double? = null,
    val originY: Double? = null,
    /** The physical size of a cell; null lets the drawn space decide. */
    val cellSize: Double? = null,
)

/** One cell of a grid, by column and row. */
@Serializable
data class GridCell(val col: Int, val row: Int)

/** A cell that is passable but costly: ground a route avoids when a cheaper way exists. */
@Serializable
data class GridCellCost(val col: Int, val row: Int, val cost: Double)

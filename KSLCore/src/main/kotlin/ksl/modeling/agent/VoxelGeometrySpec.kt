/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.modeling.agent

import kotlinx.serialization.Serializable

/**
 * A neutral, serializable description of a voxel grid's structural geometry: its dimensions, topology,
 * obstacles and costs, as a [VoxelGraph] holds them, keyed to the animated space it overlays by
 * [spaceName]. It is the 3D counterpart of [GridGeometrySpec]: [VoxelGraph.toSpec] exports one and
 * [toVoxelGraph] rebuilds the graph.
 *
 * Obstacles are listed as [blockedRuns], vertical runs of blocked voxels, so a blocked column of layers
 * (a tower, a building) is one record and its height is its run's top layer.
 *
 * [originX], [originY], [originZ] and [cellSize] place the grid in the space's world coordinates. When
 * null, the origin is 0 on z and derived from the space's bounds on x and y, and the cell size is the
 * one the grid's width gives; voxel layer k spans k times the cell size to k + 1 times it above the
 * origin's z.
 */
@Serializable
data class VoxelGeometrySpec(
    val spaceName: String,
    val cols: Int,
    val rows: Int,
    val layers: Int,
    val torus: Boolean = false,
    val movementRule: VoxelMovementRule = VoxelMovementRule.MOORE_26,
    val allowCornerCutting: Boolean = false,
    val blockedRuns: List<BlockedRun> = emptyList(),
    val voxelCosts: List<VoxelCost> = emptyList(),
    val originX: Double? = null,
    val originY: Double? = null,
    val originZ: Double? = null,
    val cellSize: Double? = null,
)

/** The blocked voxels of one column and row, from layer [fromLayer] to layer [toLayer], both included. */
@Serializable
data class BlockedRun(val col: Int, val row: Int, val fromLayer: Int, val toLayer: Int)

/** A per-voxel traversal cost carried by a [VoxelGeometrySpec]. */
@Serializable
data class VoxelCost(val col: Int, val row: Int, val layer: Int, val cost: Double)

/**
 * Rebuilds a [VoxelGraph] from this spec: dimensions, topology, obstacles and costs. The placement
 * fields are for drawing and are not part of the graph.
 */
fun VoxelGeometrySpec.toVoxelGraph(): VoxelGraph =
    VoxelGraph(cols, rows, layers, torus = torus, movementRule = movementRule, allowCornerCutting = allowCornerCutting)
        .also { g ->
            for (run in blockedRuns) for (layer in run.fromLayer..run.toLayer) g.block(Voxel(run.col, run.row, layer))
            for (c in voxelCosts) g.setVoxelCost(Voxel(c.col, c.row, c.layer), c.cost)
        }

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

package ksl.modeling.agent

import ksl.animation.animationInventory
import ksl.simulation.Model
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A voxel graph's spec lists its obstacles as vertical runs and its costs, and rebuilds the same graph. */
class VoxelGeometrySpecTest {

    private fun graph(): VoxelGraph = VoxelGraph(4, 3, 6, movementRule = VoxelMovementRule.VON_NEUMANN_6).apply {
        for (layer in 0..3) block(Voxel(1, 1, layer))   // a tower four layers tall
        block(Voxel(2, 0, 1)); block(Voxel(2, 0, 2)); block(Voxel(2, 0, 4))   // two runs in one column
        setVoxelCost(Voxel(0, 2, 5), 2.5)
        setVoxelCost(Voxel(3, 1, 0), 0.5)
    }

    @Test
    @DisplayName("The runs cover exactly the blocked voxels, a tower as one run whose top is its height")
    fun runsCoverTheBlockedVoxels() {
        val g = graph()
        val spec = g.toSpec("air", originZ = 5.0, cellSize = 10.0)
        assertEquals(listOf(BlockedRun(1, 1, 0, 3), BlockedRun(2, 0, 1, 2), BlockedRun(2, 0, 4, 4)), spec.blockedRuns)
        val covered = spec.blockedRuns.flatMap { r -> (r.fromLayer..r.toLayer).map { Voxel(r.col, r.row, it) } }.toSet()
        assertEquals(g.blockedVoxelSet, covered)
        assertEquals(Triple(4, 3, 6), Triple(spec.cols, spec.rows, spec.layers))
        assertEquals(5.0, spec.originZ)
        assertEquals(10.0, spec.cellSize)
    }

    @Test
    @DisplayName("Obstacles, costs and topology round-trip through the spec")
    fun roundTrip() {
        val g = graph()
        val rebuilt = g.toSpec("air").toVoxelGraph()
        assertEquals(g.blockedVoxelSet, rebuilt.blockedVoxelSet)
        assertEquals(2.5, rebuilt.voxelCostOf(Voxel(0, 2, 5)))
        assertEquals(0.5, rebuilt.voxelCostOf(Voxel(3, 1, 0)))
        assertEquals(VoxelMovementRule.VON_NEUMANN_6, rebuilt.movementRule)
        assertEquals(g.toSpec("air"), rebuilt.toSpec("air"))
    }

    private class Sky(parent: ksl.simulation.ModelElement) : AgentModel(parent, "Sky") {
        val ctx: Context<Agent> = Context("flyers")
        val air: ContinuousVolume<Agent> = ContinuousVolume(ctx, 0.0..40.0, 0.0..30.0, 0.0..60.0, name = "air")
    }

    @Test
    @DisplayName("Attaching a voxel graph replaces a grid graph for the same projection, and the reverse")
    fun oneGeometryPerProjection() {
        val sky = Sky(Model("Attach", autoCSVReports = false))
        sky.ctx.attachGeometry(sky.air, GridGraph(4, 3))
        sky.ctx.attachGeometry(sky.air, graph())
        assertTrue("air" in sky.ctx.voxelGeometries && "air" !in sky.ctx.geometries)
        sky.ctx.attachGeometry(sky.air, GridGraph(4, 3))
        assertTrue("air" in sky.ctx.geometries && "air" !in sky.ctx.voxelGeometries)
    }

    @Test
    @DisplayName("A voxel graph attached to a flat space is refused, and the check predicts it")
    fun aFlatSpaceRefusesAVoxelGraph() {
        val m = Model("Flat", autoCSVReports = false)
        val sky = Sky(m)
        val floor = ContinuousProjection(sky.ctx, 0.0..40.0, 0.0..30.0, name = "floor")
        kotlin.test.assertFalse(sky.ctx.acceptsVoxelGeometry(floor))
        assertTrue(sky.ctx.acceptsVoxelGeometry(sky.air))
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { sky.ctx.attachGeometry(floor, graph()) }
    }

    @Test
    @DisplayName("The inventory carries an attached voxel graph with its placement, and its footprint for 2D players")
    fun inventoryCarriesTheVoxelGeometry() {
        val m = Model("Inventory", autoCSVReports = false)
        val sky = Sky(m)
        sky.ctx.attachGeometry(sky.air, graph())
        val info = m.animationInventory().spaces.single { it.name == "air" }
        val voxels = info.voxelGeometry!!
        assertEquals(graph().toSpec("air", originX = 0.0, originY = 0.0, originZ = 0.0, cellSize = 10.0), voxels)
        assertEquals(graph().toFlattenedGridGraph().toSpec("air"), info.geometry)
        assertEquals(Pair(0.0, 60.0), Pair(info.zMin, info.zMax))
    }
}

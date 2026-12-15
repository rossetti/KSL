package ksl.app.animation.replay

import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.NetworkEdge
import ksl.app.animation.layout.NetworkNode
import ksl.app.animation.layout.SpatialSpaceDescriptor
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A space is matched by name between a layout and a trace. The trace's geometry is the model's and wins; the
 * layout keeps what is placement (a grid's cell size and origin, a network node's position).
 */
class MergedSpacesTest {

    @Test
    fun `a grid takes its shape from the trace and its placement from the layout`() {
        val authored = SpatialSpaceDescriptor.Grid("floor", cols = 4, rows = 4, cellSize = 20.0, originX = 5.0, originY = 7.0)
        val traced = SpatialSpaceDescriptor.Grid("floor", cols = 30, rows = 12, cellSize = 1.0, torus = true)
        assertEquals(
            listOf(SpatialSpaceDescriptor.Grid("floor", cols = 30, rows = 12, cellSize = 20.0, originX = 5.0, originY = 7.0, torus = true)),
            ReplayModel.mergedSpaces(listOf(authored), listOf(traced))
        )
    }

    @Test
    fun `a continuous space takes its bounds from the trace`() {
        val authored = SpatialSpaceDescriptor.Continuous("yard", 0.0, 10.0, 0.0, 10.0)
        val traced = SpatialSpaceDescriptor.Continuous("yard", 0.0, 25.0, 0.0, 30.0, torus = true)
        assertEquals(listOf(traced), ReplayModel.mergedSpaces(listOf(authored), listOf(traced)))
    }

    @Test
    fun `a network takes nodes and edges from the trace and positions from the layout`() {
        val authored = SpatialSpaceDescriptor.Network(
            "net", nodes = listOf(NetworkNode("a", LayoutPoint(1.0, 2.0)), NetworkNode("gone", LayoutPoint(9.0, 9.0)))
        )
        val traced = SpatialSpaceDescriptor.Network(
            "net",
            nodes = listOf(NetworkNode("a", LayoutPoint(50.0, 50.0)), NetworkNode("b", LayoutPoint(60.0, 60.0))),
            edges = listOf(NetworkEdge("a", "b", 2.0))
        )
        assertEquals(
            listOf(
                SpatialSpaceDescriptor.Network(
                    "net",
                    nodes = listOf(NetworkNode("a", LayoutPoint(1.0, 2.0)), NetworkNode("b", LayoutPoint(60.0, 60.0))),
                    edges = listOf(NetworkEdge("a", "b", 2.0))
                )
            ),
            ReplayModel.mergedSpaces(listOf(authored), listOf(traced))
        )
    }

    @Test
    fun `a space only one side names is drawn as that side gives it, the layout's first`() {
        val onlyAuthored = SpatialSpaceDescriptor.Continuous("drawn", 0.0, 1.0, 0.0, 1.0)
        val shared = SpatialSpaceDescriptor.Grid("g", 2, 2, 1.0)
        val onlyTraced = SpatialSpaceDescriptor.Continuous("traced", 0.0, 5.0, 0.0, 5.0)
        assertEquals(
            listOf(onlyAuthored, shared, onlyTraced),
            ReplayModel.mergedSpaces(listOf(onlyAuthored, shared), listOf(onlyTraced, shared))
        )
    }

    @Test
    fun `a different kind under the same name is drawn as the trace gives it`() {
        val authored = SpatialSpaceDescriptor.Grid("s", 3, 3, 10.0)
        val traced = SpatialSpaceDescriptor.Continuous("s", 0.0, 9.0, 0.0, 9.0)
        assertEquals(listOf(traced), ReplayModel.mergedSpaces(listOf(authored), listOf(traced)))
    }

    @Test
    fun `with no layout spaces the trace's are drawn, and with no trace the layout's`() {
        val grid = SpatialSpaceDescriptor.Grid("g", 2, 2, 1.0)
        assertEquals(listOf(grid), ReplayModel.mergedSpaces(emptyList(), listOf(grid)))
        assertEquals(listOf(grid), ReplayModel.mergedSpaces(listOf(grid), emptyList()))
    }
}

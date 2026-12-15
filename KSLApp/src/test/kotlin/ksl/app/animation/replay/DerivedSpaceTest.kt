package ksl.app.animation.replay

import ksl.animation.AnimationEvent
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.SpatialSpaceDescriptor
import ksl.app.animation.io.AnimationSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The spaces a replay draws, and the bounds agents wrap around, when the layout and the trace both name spaces. */
class DerivedSpaceTest {

    @Test
    fun `effectiveSpaces falls back to the trace SpaceDefined when the layout has none`() {
        val layout = AnimationLayout(title = "no spaces") // deliberately no gridSpace/continuousSpace
        val events = listOf(
            AnimationEvent.SpaceDefined(0.0, "floor", "Grid", cols = 20, rows = 20, cellSize = 1.0, torus = true)
        )
        val r = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events))

        val grid = r.effectiveSpaces.filterIsInstance<SpatialSpaceDescriptor.Grid>().single()
        assertEquals("floor", grid.name)
        assertEquals(20, grid.cols)
        assertEquals(20, grid.rows)
        assertTrue(grid.torus)
    }

    @Test
    fun `a space only the layout names is kept beside the trace's`() {
        val layout = AnimationLayout(
            spaces = listOf(SpatialSpaceDescriptor.Grid("authored", cols = 5, rows = 5, cellSize = 2.0))
        )
        val events = listOf(AnimationEvent.SpaceDefined(0.0, "floor", "Grid", cols = 20, rows = 20))
        val r = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events))

        assertEquals(listOf("authored", "floor"), r.effectiveSpaces.map { it.name })
    }

    @Test
    fun `agents wrap around the trace's grid, placed by the layout`() {
        // The saved layout is older than the model: 20 columns, no wrapping. The trace says 30 and wraps.
        val layout = AnimationLayout(
            spaces = listOf(SpatialSpaceDescriptor.Grid("floor", cols = 20, rows = 10, cellSize = 2.0, originX = 1.0))
        )
        val events = listOf(AnimationEvent.SpaceDefined(0.0, "floor", "Grid", cols = 30, rows = 10, cellSize = 1.0, torus = true))
        val r = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events))

        assertEquals(TorusBounds(1.0, 0.0, 60.0, 20.0), r.torusBounds)
    }

    @Test
    fun `a layout that wraps no longer wraps when the trace's space does not`() {
        val layout = AnimationLayout(
            spaces = listOf(SpatialSpaceDescriptor.Continuous("yard", 0.0, 10.0, 0.0, 10.0, torus = true))
        )
        val events = listOf(AnimationEvent.SpaceDefined(0.0, "yard", "Continuous", xMin = 0.0, xMax = 25.0, yMin = 0.0, yMax = 30.0))
        val r = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events))

        assertNull(r.torusBounds)
    }

    @Test
    fun `without a trace the layout's wrapping space is used`() {
        val layout = AnimationLayout(
            spaces = listOf(SpatialSpaceDescriptor.Continuous("yard", 0.0, 10.0, 0.0, 20.0, torus = true))
        )
        val r = ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), emptyList()))

        assertEquals(TorusBounds(0.0, 0.0, 10.0, 20.0), r.torusBounds)
    }
}

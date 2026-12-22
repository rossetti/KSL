package ksl.app.animation.scene

import ksl.animation.AnimationEvent
import ksl.animation.AnimationTraceHeader
import ksl.animation.FlowCell
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** A 2D scene draws a flow field over a voxel space as one cell per column and row, at its least distance. */
class LayeredFlowFieldSceneTest {

    private fun flowRects(field: AnimationEvent.FlowFieldDefined): List<DrawCmd.Rect> {
        val model = ReplayModel.build(
            AnimationSource(layout = null, header = AnimationTraceHeader(), events = listOf(field, AnimationEvent.ReplicationStarted(5.0, 1)))
        )
        val scene = SceneBuilder(model, SceneOptions(showFlowField = true)).build(1.0)
        return scene.layers.filter { it.name == "flowField" }.flatMap { it.commands }.filterIsInstance<DrawCmd.Rect>()
    }

    @Test
    @DisplayName("A layered field draws one cell per column and row, colored by its least distance over the layers")
    fun oneCellPerColumn() {
        val layered = AnimationEvent.FlowFieldDefined(
            0.0, "air", cols = 2, rows = 1, cellSize = 10.0, originX = 0.0, originY = 0.0,
            cells = listOf(
                FlowCell(0, 0, 8.0, layer = 0), FlowCell(0, 0, 2.0, layer = 1), FlowCell(0, 0, 6.0, layer = 2),
                FlowCell(1, 0, 4.0, layer = 0),
            ),
            maxDistance = 8.0, layers = 3
        )
        val flat = AnimationEvent.FlowFieldDefined(
            0.0, "air", cols = 2, rows = 1, cellSize = 10.0, originX = 0.0, originY = 0.0,
            cells = listOf(FlowCell(0, 0, 2.0), FlowCell(1, 0, 4.0)),
            maxDistance = 8.0
        )
        val drawn = flowRects(layered)
        assertEquals(2, drawn.size, "one cell per column and row")
        assertEquals(flowRects(flat), drawn, "drawn as the flat field of least distances")
    }
}

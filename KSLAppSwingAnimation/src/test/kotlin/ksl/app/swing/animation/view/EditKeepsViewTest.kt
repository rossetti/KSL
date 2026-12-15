package ksl.app.swing.animation.view

import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.NetworkStationLayoutElement
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The layout editor replaces the preview after every edit. Replacing it keeps the view, so the picture does not
 * jump while elements are placed or dragged; opening a replay, or resetting the view, frames the new world.
 */
class EditKeepsViewTest {

    private fun model(vararg queues: QueueLayoutElement): ReplayModel = ReplayModel.build(
        AnimationSource(
            AnimationLayout(
                width = 1000.0, height = 700.0,
                stations = listOf(NetworkStationLayoutElement("Dock", LayoutPoint(100.0, 100.0))),
                queues = queues.toList()
            ),
            AnimationTraceHeader(), emptyList()
        )
    )

    // A queue beside the station makes the content a thin strip, which the scene frames on its own.
    private val strip = QueueLayoutElement("Line", LayoutPoint(300.0, 110.0), spacing = 10.0, maxShown = 4)

    @Test
    fun `an edit keeps the view where it was`() {
        val canvas = SimulationCanvas().apply { setSize(800, 600); replay = model() }
        val before = canvas.worldTransform()
        canvas.replaceReplay(model(strip))
        assertEquals(before, canvas.worldTransform(), "placing an element must not move the picture")
    }

    @Test
    fun `an edit keeps the user's zoom`() {
        val canvas = SimulationCanvas().apply { setSize(800, 600); replay = model() }
        canvas.zoomIn()
        canvas.replaceReplay(model(strip))
        assertEquals(1.25, canvas.zoomLevel, 1e-12, "a drag step must not undo the zoom")
    }

    @Test
    fun `fit and a fresh replay frame the new world`() {
        val canvas = SimulationCanvas().apply { setSize(800, 600); replay = model() }
        val sheet = canvas.worldTransform()
        canvas.replaceReplay(model(strip))
        canvas.resetView()
        assertNotEquals(sheet, canvas.worldTransform(), "Fit frames the edited layout afresh")
        val opened = SimulationCanvas().apply { setSize(800, 600); replay = model(strip) }
        assertEquals(opened.worldTransform(), canvas.worldTransform(), "Fit gives what opening the layout gives")
    }

    @Test
    fun `a label grown by an edit does not move the picture`() {
        fun named(label: String?) = ReplayModel.build(
            AnimationSource(
                AnimationLayout(
                    width = 1000.0, height = 700.0,
                    stations = listOf(NetworkStationLayoutElement("Dock", LayoutPoint(900.0, 100.0), label = label))
                ),
                AnimationTraceHeader(), emptyList()
            )
        )
        val canvas = SimulationCanvas().apply { setSize(800, 600); replay = named(null) }
        val before = canvas.worldTransform()
        canvas.replaceReplay(named("The Receiving Dock At The East End"))
        assertEquals(before, canvas.worldTransform(), "retitling an element must not move the picture")
    }
}

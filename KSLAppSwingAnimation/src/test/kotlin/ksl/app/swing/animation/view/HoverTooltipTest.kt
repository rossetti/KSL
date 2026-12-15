package ksl.app.swing.animation.view

import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import java.awt.event.MouseEvent
import java.awt.geom.Point2D
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The canvas names the element under the pointer, with its kind, and nothing elsewhere. */
class HoverTooltipTest {

    private val canvas = SimulationCanvas().apply {
        setSize(600, 400)
        replay = ReplayModel.build(
            AnimationSource(
                AnimationLayout(
                    width = 600.0, height = 400.0,
                    resources = listOf(ResourceLayoutElement("Pharmacist", LayoutPoint(400.0, 200.0))),
                    queues = listOf(QueueLayoutElement("PharmacyQ", LayoutPoint(150.0, 200.0)))
                ),
                AnimationTraceHeader(), emptyList()
            )
        )
    }

    private fun tipAt(worldX: Double, worldY: Double): String? {
        val p = canvas.worldTransform().transform(Point2D.Double(worldX, worldY), null)
        val event = MouseEvent(canvas, MouseEvent.MOUSE_MOVED, 0L, 0, p.x.toInt(), p.y.toInt(), 0, false)
        return canvas.getToolTipText(event)
    }

    @Test
    fun `the element under the pointer is named with its kind`() {
        assertEquals("Pharmacist (Resource)", tipAt(400.0, 200.0))
        assertEquals("PharmacyQ (Queue)", tipAt(150.0, 200.0))
    }

    @Test
    fun `empty space shows no tooltip`() {
        assertNull(tipAt(280.0, 60.0))
    }

    @Test
    fun `in the isometric view the pointer names what is drawn under it, the top of a block included`() {
        canvas.projection = ksl.app.animation.layout.ViewProjection.ISOMETRIC
        val size = canvas.replay!!.layout!!.resources.single().size
        fun tipAtDrawn(x: Double, y: Double, z: Double): String? {
            val (u, v) = ksl.app.animation.scene.IsoProjection().project(x, y, z)
            return tipAt(u, v)
        }
        assertEquals("Pharmacist (Resource)", tipAtDrawn(400.0, 200.0, size), "the middle of the block's top")
        assertEquals("Pharmacist (Resource)", tipAtDrawn(400.0, 200.0, 0.0))
        assertEquals("PharmacyQ (Queue)", tipAtDrawn(150.0, 200.0, 0.0))
        assertNull(tipAtDrawn(280.0, 60.0, 0.0))
    }

    @Test
    fun `a refreshed layout whose first view turns isometric is framed as the isometric view`() {
        val replay = canvas.replay!!
        canvas.view() // framed in plan
        val corner = ksl.app.animation.layout.LayoutPresentation(
            views = listOf(ksl.app.animation.layout.LayoutView("Corner", projection = ksl.app.animation.layout.ViewProjection.ISOMETRIC))
        )
        canvas.presentation = corner
        canvas.replaceReplay(replay)
        val fresh = SimulationCanvas().apply { setSize(600, 400); presentation = corner; this.replay = replay }
        assertEquals(fresh.view(), canvas.view(), "framed afresh, not on the plan's world")
    }
}

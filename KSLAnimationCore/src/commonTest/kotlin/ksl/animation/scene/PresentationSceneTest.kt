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

package ksl.app.animation.scene

import ksl.animation.AnimationEvent
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.BackgroundElement
import ksl.app.animation.layout.BackgroundKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.geom.BoundingBox
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.layout.LayoutArea
import ksl.app.animation.layout.LayoutLayer
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.TimeWindow
import ksl.app.animation.layout.WorldRect
import ksl.app.animation.replay.ReplayModel
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Layers, areas and views in the scene: drawing order, hiding, collapsing and framing. */
class PresentationSceneTest {

    private val layout = AnimationLayout(
        queues = listOf(QueueLayoutElement("Nurse:Q", LayoutPoint(250.0, 200.0), growthDegrees = 180.0)),
        resources = listOf(ResourceLayoutElement("Nurse", LayoutPoint(300.0, 200.0), size = 20.0)),
        background = listOf(BackgroundElement(BackgroundKind.TEXT, listOf(LayoutPoint(20.0, 20.0)), text = "Clinic floor")),
    )

    // Patient 1 is with the nurse, patients 2 and 3 wait, and patient 4 walks across the clinic from x=100 to x=400.
    private val events = listOf(
        """{"event":"EntityCreated","simTime":1.0,"entityId":1,"entityType":"Patient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":2,"entityType":"Patient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":3,"entityType":"Patient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":4,"entityType":"Visitor"}""",
        """{"event":"SeizeQueued","simTime":1.0,"entityId":1,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"SeizeAllocated","simTime":1.0,"entityId":1,"resourceName":"Nurse","amountAllocated":1}""",
        """{"event":"ResourceStateChanged","simTime":1.0,"resourceName":"Nurse","state":"Busy","busyUnits":1,"capacity":1}""",
        """{"event":"SeizeQueued","simTime":2.0,"entityId":2,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"SeizeQueued","simTime":3.0,"entityId":3,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"MoveStarted","simTime":1.0,"entityId":4,"fromX":100.0,"fromY":200.0,"toX":400.0,"toY":200.0,"velocity":10.0,"duration":30.0,"arrivalTime":31.0,"fromZ":0.0,"toZ":0.0,"fromLocationName":null,"toLocationName":null}""",
    ).map { AnimationEvent.decodeFromLine(it) }

    private val nurse = MemberRef(MemberKind.RESOURCE, "Nurse")
    private val line = MemberRef(MemberKind.QUEUE, "Nurse:Q")
    private val floor = MemberRef(MemberKind.BACKGROUND, "0")
    private val clinic = WorldRect(230.0, 170.0, 340.0, 230.0)

    private fun builder(presentation: LayoutPresentation, view: LayoutView = presentation.initialView()) =
        SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events)), SceneOptions(showLegend = false),
            presentation = presentation, view = view)

    /** Whether some command of [scene] is drawn at about ([x], [y]) in world units. */
    private fun drawnAt(scene: Scene, x: Double, y: Double, tol: Double = 3.0): Boolean = scene.layers.any { l ->
        l.commands.any { c ->
            val (cx, cy) = when (c) {
                is DrawCmd.Glyph -> c.cx to c.cy
                is DrawCmd.Circle -> c.cx to c.cy
                else -> return@any false
            }
            abs(cx - x) <= tol && abs(cy - y) <= tol
        }
    }

    private fun texts(scene: Scene): List<String> = scene.layers.flatMap { it.commands }.filterIsInstance<DrawCmd.Text>().map { it.text }

    @Test
    fun withNoneTheSceneIsUnchanged() {
        val plain = SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events)), SceneOptions(showLegend = false))
        assertEquals(plain.build(5.0), builder(LayoutPresentation()).build(5.0))
    }

    @Test
    fun layersAreDrawnInTheirOrderAfterTheUnlistedThings() {
        val p = LayoutPresentation(layers = listOf(LayoutLayer("Staff", members = listOf(nurse)), LayoutLayer("Floor", members = listOf(floor))))
        val names = builder(p).build(5.0).layers.map { it.name }
        assertTrue("queues" in names, "the queue is in no layer, so it is drawn with the unlisted things")
        assertTrue(names.indexOf("resources@Staff") > names.indexOf("queues"), "a layer comes after the unlisted things")
        assertTrue(names.indexOf("background@Floor") > names.indexOf("resources@Staff"), "layers come in the order listed")
        assertFalse("background" in names, "the floor text is drawn in its layer only")
    }

    @Test
    fun aHiddenLayerIsNotDrawn() {
        val p = LayoutPresentation(layers = listOf(LayoutLayer("Staff", visible = false, members = listOf(nurse, line))))
        val scene = builder(p).build(5.0)
        assertTrue(scene.layers.none { it.name.endsWith("@Staff") })
        assertFalse(drawnAt(scene, 300.0, 200.0, tol = 12.0), "the nurse and the patient with her are hidden")
        assertTrue(drawnAt(scene, 140.0, 200.0), "the walking visitor is in no layer and is drawn")
        val shown = builder(p, p.initialView().copy(hiddenLayers = emptyList())).build(5.0)
        assertTrue(shown.layers.any { it.name == "resources@Staff" }, "a view that hides no layer shows it")
    }

    @Test
    fun aCollapsedAreaIsABlockWithItsCountAndHidesWhatIsInside() {
        val p = LayoutPresentation(areas = listOf(LayoutArea("Clinic", members = listOf(nurse, line), boundary = clinic, title = "Nurse station")))
        val b = builder(p, LayoutView("Collapsed", collapsedAreas = listOf("Clinic")))

        val before = b.build(5.0)
        assertTrue(drawnAt(before, 140.0, 200.0), "the visitor is drawn before reaching the area")
        assertFalse(drawnAt(before, 250.0, 200.0), "the waiting patients are not drawn")
        val block = assertNotNull(before.layer("collapsedAreas"))
        assertTrue(block.commands.any { it is DrawCmd.Rect && it.x == clinic.minX && it.y == clinic.minY })
        assertTrue("Nurse station" in texts(before))
        assertTrue("3 entities" in texts(before), texts(before).toString())

        val inside = b.build(15.0) // the visitor is at x=240, inside the area
        assertFalse(drawnAt(inside, 240.0, 200.0), "the visitor is not drawn inside the area")
        assertTrue("4 entities" in texts(inside), "and is counted")

        val after = b.build(28.0) // at x=370, past the area
        assertTrue(drawnAt(after, 370.0, 200.0), "the visitor is drawn again after leaving")
        assertTrue("3 entities" in texts(after))
    }

    @Test
    fun anEntityWhoseClassIsLayeredIsStillHiddenAndCountedInItsCollapsedArea() {
        // A long queue reaches well past the area's region, which is drawn around the queue's head and the nurse.
        val long = layout.copy(queues = listOf(QueueLayoutElement("Nurse:Q", LayoutPoint(250.0, 200.0), growthDegrees = 180.0, spacing = 40.0)))
        val p = LayoutPresentation(
            layers = listOf(LayoutLayer("People", members = listOf(MemberRef(MemberKind.OBJECT_CLASS, "Patient")))),
            areas = listOf(LayoutArea("Clinic", members = listOf(nurse, line))),
        )
        val b = SceneBuilder(ReplayModel.build(AnimationSource(long, AnimationTraceHeader(), events)), SceneOptions(showLegend = false),
            presentation = p, view = LayoutView("C", collapsedAreas = listOf("Clinic")))
        val scene = b.build(5.0)
        assertFalse(drawnAt(scene, 170.0, 200.0, tol = 8.0), "a waiting patient far down the line is hidden with its queue")
        assertTrue("3 entities" in texts(scene), texts(scene).toString())
    }

    @Test
    fun anExpandedAreaDrawsAsUsual() {
        val p = LayoutPresentation(areas = listOf(LayoutArea("Clinic", members = listOf(nurse, line), boundary = clinic)))
        val scene = builder(p).build(5.0)
        assertNull(scene.layer("collapsedAreas"))
        assertTrue(drawnAt(scene, 250.0, 200.0, tol = 12.0), "the waiting patients are drawn")
    }

    @Test
    fun aViewFramesItsAreaAndShowsItsTimeWindow() {
        val p = LayoutPresentation(
            areas = listOf(LayoutArea("Clinic", members = listOf(nurse, line), boundary = clinic)),
            views = listOf(LayoutView("Clinic", area = "Clinic", timeWindow = TimeWindow(2.0, 10.0))),
        )
        val b = builder(p)
        assertEquals("Clinic", b.view.name, "a layout with views opens on its home view")
        assertEquals(BoundingBox(clinic.minX, clinic.minY, clinic.maxX, clinic.maxY), b.viewWorld())
        assertEquals(2.0, b.viewTimeRange().start)
        assertEquals(3.0, b.viewTimeRange().endInclusive, "the window is cut to the run, whose last event is at 3")
        val framed = builder(p, LayoutView("Frame", frame = WorldRect(0.0, 0.0, 50.0, 40.0)))
        assertEquals(BoundingBox(0.0, 0.0, 50.0, 40.0), framed.viewWorld())
    }

    @Test
    fun aLabelGoesWhenItsElementIsTooSmallToReadItBy() {
        val b = builder(LayoutPresentation())
        assertTrue("Nurse" in texts(b.build(5.0, scale = 1.0)), "the nurse is 20 pixels across")
        assertFalse("Nurse" in texts(b.build(5.0, scale = 0.2)), "and 4 pixels across far out")
        assertTrue("Nurse" in texts(b.build(5.0)), "without a scale every label is drawn")
    }
}

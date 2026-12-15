package ksl.app.swing.animation.app

import ksl.animation.ElementKind
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.ViewCorner
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.WorldRect
import ksl.app.animation.layout.addToLayer
import ksl.app.animation.layout.putView
import ksl.app.animation.layout.validate
import ksl.examples.book.chapter8.TestAndRepairShopWithMovableResources
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.Model
import ksl.simulation.ModelBuilderIfc
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Layout tab puts elements in layers and areas and saves what the preview frames as a view. Headless. */
class LayoutPresentationEditingTest {

    @TempDir
    lateinit var tempRoot: Path

    private val builder = object : ModelBuilderIfc {
        override fun build(modelConfiguration: Map<String, String>?, experimentRunParameters: ExperimentRunParametersIfc?): Model =
            Model("TREdit").apply { TestAndRepairShopWithMovableResources(this, "TR") }
    }

    private fun <T> onEdt(block: () -> T): T {
        var r: Result<T> = Result.failure(IllegalStateException("not run"))
        SwingUtilities.invokeAndWait { r = runCatching(block) }
        return r.getOrThrow()
    }

    @Test
    fun `elements go in layers and areas, and the framing is saved as a view`() {
        val c = AnimationAppController("Anim", builder).apply { workspaceOverride = Files.createTempDirectory(tempRoot, "ws") }
        try {
            onEdt {
                val panel = LayoutPanel(c)
                c.newBlankLayout()
                c.addLayoutElement(ElementKind.RESOURCE, "Test1")
                c.addLayoutElement(ElementKind.QUEUE, "Test1:Q")
                panel.setSize(800, 600)
                fun layOut(c: java.awt.Container) { c.doLayout(); c.components.forEach { if (it is java.awt.Container) layOut(it) } }
                layOut(panel)
                panel.refreshForTest()
                val both = listOf(ElementKind.RESOURCE to "Test1", ElementKind.QUEUE to "Test1:Q")
                panel.addToLayer("Testing", both)
                panel.addToArea("Bench", both)
                panel.addToArea("Elsewhere", listOf(ElementKind.RESOURCE to "Not placed"))
                panel.saveFramingAsView("Start")

                val p = c.presentation.value
                val members = listOf(MemberRef(MemberKind.RESOURCE, "Test1"), MemberRef(MemberKind.QUEUE, "Test1:Q"))
                assertEquals(members, p.layer("Testing")!!.members)
                assertEquals(members, p.area("Bench")!!.members)
                assertEquals(emptyList(), p.area("Elsewhere")!!.members, "an element the layout does not place is left out")
                assertNotNull(p.view("Start")!!.frame, "the view frames what the preview showed")
                assertTrue(c.layoutDirty.value, "the edits are unsaved changes to the layout")

                panel.armArea("Bench")
                panel.placeAreaBoundary(120.0, 90.0, 20.0, 10.0)
                assertEquals(WorldRect(20.0, 10.0, 120.0, 90.0), c.presentation.value.area("Bench")!!.boundary, "a dragged rectangle is the boundary")
                panel.armArea("Yard")
                panel.placeAreaBoundary(0.0, 0.0, 50.0, 40.0)
                assertEquals(emptyList(), c.presentation.value.area("Yard")!!.members, "drawing a new area makes it, empty")
                panel.armArea("Stray")
                panel.placeAreaBoundary(0.0, 0.0, 1.0, 1.0)
                assertEquals(null, c.presentation.value.area("Stray"), "a stray click makes nothing")

                // A generated layout replaces the areas; the views and layers it keeps name nothing that is gone.
                c.addBackgroundText(10.0, 10.0, "Note", "#333333")
                c.setPresentation(c.presentation.value
                    .addToLayer("Notes", listOf(MemberRef(MemberKind.BACKGROUND, "0")))
                    .putView(ksl.app.animation.layout.LayoutView("Bench view", area = "Bench", collapsedAreas = listOf("Yard"))))
                c.autoLayout()
                val after = c.presentation.value
                assertEquals(emptyList(), after.validate(c.layout.value!!), "nothing names what the new layout lacks")
                assertEquals(emptyList(), after.layer("Notes")!!.members, "a shape named by its place named one of the old layout")
                assertEquals(null, after.view("Bench view")!!.area)
            }
        } finally {
            c.close()
        }
    }

    @Test
    fun `a layout is edited in plan view, whatever projection its views state`() {
        val c = AnimationAppController("Anim", builder).apply { workspaceOverride = Files.createTempDirectory(tempRoot, "ws") }
        try {
            onEdt {
                val panel = LayoutPanel(c)
                c.newBlankLayout()
                c.addLayoutElement(ElementKind.RESOURCE, "Test1")
                c.setPresentation(c.presentation.value.putView(
                    ksl.app.animation.layout.LayoutView("Corner", projection = ksl.app.animation.layout.ViewProjection.ISOMETRIC)
                ))
                assertEquals("Corner", c.presentation.value.initialView().name)
                panel.moveForTest(ElementKind.RESOURCE, "Test1", 50.0, 50.0) // an edit redraws the preview
                assertEquals(c.presentation.value, panel.previewPresentationForTest(), "the preview has the views")
                assertTrue(!panel.editorIsometricForTest(), "the editor draws plan though the home view is isometric")
            }
        } finally {
            c.close()
        }
    }

    @Test
    fun `a view is shown from above or from one corner, and keeps it when its framing is saved again`() {
        val c = AnimationAppController("Anim", builder).apply { workspaceOverride = Files.createTempDirectory(tempRoot, "ws") }
        try {
            onEdt {
                val panel = LayoutPanel(c)
                c.newBlankLayout()
                c.addLayoutElement(ElementKind.RESOURCE, "Test1")
                panel.saveFramingAsView("Start")
                fun start() = c.presentation.value.view("Start")!!

                panel.showViewFrom("Start", ViewCorner.NORTH_WEST)
                assertEquals(ViewProjection.ISOMETRIC, start().projection)
                assertEquals(ViewCorner.NORTH_WEST, start().corner)
                assertTrue(c.layoutDirty.value, "the change is an unsaved change to the layout")
                panel.saveFramingAsView("Start")
                assertEquals(ViewCorner.NORTH_WEST, start().corner, "saving the framing again keeps the corner")

                panel.showViewFrom("Start", ViewCorner.SOUTH_EAST)
                assertEquals(ViewProjection.ISOMETRIC, start().projection)
                assertEquals(null, start().corner, "the south-east corner is stored as no corner")

                panel.showViewFrom("Start", null)
                assertEquals(ViewProjection.PLAN, start().projection, "no corner is the view from above")
                assertEquals(null, start().corner)
            }
        } finally {
            c.close()
        }
    }

    @Test
    fun `an element is given a height, a turn and a model, and the layout a world scale`() {
        val c = AnimationAppController("Anim", builder).apply { workspaceOverride = Files.createTempDirectory(tempRoot, "ws") }
        try {
            onEdt {
                val panel = LayoutPanel(c)
                c.newBlankLayout()
                c.addLayoutElement(ElementKind.RESOURCE, "Test1")
                c.addLayoutElement(ElementKind.QUEUE, "Test1:Q")
                val test1 = MemberRef(MemberKind.RESOURCE, "Test1")
                assertEquals(null, panel.setAppearance(test1, mapOf("height" to "1.5", "rotation" to "90", "busyAsset" to "bench-busy", "asset" to " ")))
                val look = c.presentation.value.appearanceOf(test1)!!
                assertEquals(1.5, look.height)
                assertEquals(90.0, look.rotation)
                assertEquals("bench-busy", look.busyAsset)
                assertEquals(null, look.asset, "a blank field states nothing")
                assertTrue(c.layoutDirty.value)

                assertTrue(panel.setAppearance(test1, mapOf("height" to "tall"))!!.contains("number"))
                assertTrue(panel.setAppearance(test1, mapOf("height" to "-1"))!!.contains("height"))
                assertTrue(panel.setAppearance(MemberRef(MemberKind.QUEUE, "Test1:Q"), mapOf("height" to "1"))!!.contains("takes no height"))
                assertEquals(1.5, c.presentation.value.appearanceOf(test1)!!.height, "a refused value changes nothing")

                assertEquals(null, panel.setAppearance(test1, emptyMap()))
                assertEquals(null, c.presentation.value.appearanceOf(test1), "all fields blank removes the appearance")

                assertEquals(null, panel.setWorldScale("0.05"))
                assertEquals(0.05, c.presentation.value.worldScale)
                assertTrue(panel.setWorldScale("0") != null)
                assertEquals(null, panel.setWorldScale(""))
                assertEquals(null, c.presentation.value.worldScale)
            }
        } finally {
            c.close()
        }
    }

    @Test
    fun `a turned storage or image is picked and resized where it is drawn`() {
        val c = AnimationAppController("Anim", builder).apply { workspaceOverride = Files.createTempDirectory(tempRoot, "ws") }
        try {
            onEdt {
                val panel = LayoutPanel(c)
                c.newBlankLayout()
                c.addStorage("Bench", 100.0, 100.0, 100.0, 40.0, ksl.app.animation.layout.StorageStyle.LINE, 10.0, 30, 0, true, null)
                c.addBackgroundImage("floor.png", 0.0, 0.0, 100.0, 50.0)
                panel.refreshForTest()
                assertEquals(null, panel.storageAtWorldForTest(160.0, 160.0), "unturned, the storage is not drawn there")
                assertEquals(null, panel.pickShapeAtWorldForTest(50.0, 70.0))
                assertEquals(null, panel.setAppearance(MemberRef(MemberKind.STORAGE, "Bench"), mapOf("rotation" to "90")))
                assertEquals(null, panel.setAppearance(MemberRef(MemberKind.BACKGROUND, "0"), mapOf("rotation" to "90")))
                assertEquals("Bench", panel.storageAtWorldForTest(160.0, 160.0), "turned a quarter, it reaches down there")
                assertEquals(0, panel.pickShapeAtWorldForTest(50.0, 70.0))

                // Dragging a resize grip to where the turned corner is drawn leaves the size as it was.
                panel.resizeStorageForTest("Bench", 130.0, 170.0)
                val bench = c.layout.value!!.storages.single()
                assertEquals(100.0, bench.width, 1e-9)
                assertEquals(40.0, bench.height, 1e-9)
                panel.resizeShapeForTest(0, 25.0, 75.0)
                val image = c.layout.value!!.background.single()
                assertEquals(100.0, image.points[1].x, 1e-9)
                assertEquals(50.0, image.points[1].y, 1e-9)
            }
        } finally {
            c.close()
        }
    }
}

package ksl.app.swing.animation.app

import ksl.animation.ElementKind
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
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
}

package ksl.app.swing.animation.app

import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ksl.app.animation.layout.LayoutArea
import ksl.app.animation.layout.LayoutDocument
import ksl.app.animation.layout.LayoutLayer
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.TimeWindow
import ksl.app.session.RunResult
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
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The replay tab shows a layout's views, and shows or hides its layers and collapses its areas. Headless. */
class ReplayViewsTest {

    @TempDir
    lateinit var tempRoot: Path

    private val builder = object : ModelBuilderIfc {
        override fun build(modelConfiguration: Map<String, String>?, experimentRunParameters: ExperimentRunParametersIfc?): Model =
            Model("TRViews").apply {
                numberOfReplications = 1
                lengthOfReplication = 30.0
                TestAndRepairShopWithMovableResources(this, "TR")
            }
    }

    private fun <T> onEdt(block: () -> T): T {
        var r: Result<T> = Result.failure(IllegalStateException("not run"))
        SwingUtilities.invokeAndWait { r = runCatching(block) }
        return r.getOrThrow()
    }

    @Test
    fun `the replay shows a layout's views, layers and areas`() {
        val c = AnimationAppController("Anim", builder).apply { workspaceOverride = Files.createTempDirectory(tempRoot, "ws") }
        try {
            c.submit()
            assertIs<RunResult.Completed>(runBlocking { withTimeout(60_000) { c.lastResult.filterNotNull().first() } })
            val trace = c.lastTraceFile.value!!
            c.autoLayout()
            val layout = c.layout.value!!
            val proposed = c.presentation.value
            assertTrue(proposed.areas.isNotEmpty(), "auto layout proposes areas from the model's parts")
            val testers = layout.resources.filter { it.resourceName.startsWith("Test") }.map { MemberRef(MemberKind.RESOURCE, it.resourceName) }
            val presentation = proposed.copy(
                layers = listOf(LayoutLayer("Testing", members = testers)),
                areas = proposed.areas + LayoutArea("Bench", members = emptyList()),
                views = listOf(LayoutView("Late", hiddenLayers = listOf("Testing"), collapsedAreas = listOf("Bench"), timeWindow = TimeWindow(10.0, 20.0))),
            )
            val file = Files.createDirectories(c.layoutsDir).resolve("views.lay.toml")
            LayoutDocument(layout, presentation).write(file)

            onEdt {
                val panel = ReplayPanel(c)
                panel.loadTraceForTest(trace)
                panel.selectSavedLayoutForTest("views.lay.toml")
                assertEquals(listOf("Whole layout", "Late"), panel.viewChoicesForTest())
                val canvas = panel.previewCanvasForTest()
                assertEquals("Late", canvas.shownView.name, "the replay opens on the home view, the first listed")
                assertEquals(10.0..20.0, panel.playbackRangeForTest(), "the view plays its part of the run")
                panel.selectViewForTest(0)
                val run = panel.playbackRangeForTest()
                assertTrue(run.start < 10.0 && run.endInclusive > 20.0, "the whole layout plays the whole run")
                panel.seekForTest(run.endInclusive)
                panel.selectViewForTest(1)
                assertEquals(10.0, panel.playbackTimeForTest(), "a view chosen after its part of the run plays it from its start, not its last frame")
                assertEquals(listOf("Testing" to false), panel.layerItemsForTest())
                assertTrue(panel.areaItemsForTest().any { it == "Collapse Bench" to true })

                panel.clickLayerItemForTest(0)
                assertEquals(emptyList(), canvas.shownView.hiddenLayers, "ticking a layer shows it")
                val bench = panel.areaItemsForTest().indexOfFirst { it.first == "Collapse Bench" }
                panel.clickAreaItemForTest(bench)
                assertEquals(emptyList(), canvas.shownView.collapsedAreas, "unticking an area expands it")

                val exported = panel.exportedPresentationForTest()
                assertEquals(canvas.shownView, exported.views.first(), "an exported page opens on the view as it is set")
                assertEquals(1, exported.views.size)
                panel.selectViewForTest(0)
                assertEquals(listOf("Whole layout", "Late"), panel.exportedPresentationForTest().views.map { it.name })

                // The file's view changes its part of the run: the replay plays the new part.
                panel.selectViewForTest(1)
                LayoutDocument(layout, presentation.copy(views = listOf(presentation.views.single().copy(timeWindow = TimeWindow(5.0, 15.0)))))
                    .write(file)
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000))
                panel.refreshChangedLayout(activeReloaded = false)
                assertEquals(5.0..15.0, panel.playbackRangeForTest(), "a refreshed view plays its new part of the run")

                // A view of the modeler's own named like the whole layout is kept in an exported page.
                LayoutDocument(layout, presentation.copy(views = presentation.views + LayoutView("Whole layout", hiddenLayers = listOf("Testing"))))
                    .write(file)
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 10_000))
                panel.refreshChangedLayout(activeReloaded = false)
                panel.selectViewForTest(0)
                val names = panel.exportedPresentationForTest().views.map { it.name }
                assertEquals(3, names.toSet().size, "every view is kept: $names")

                // A view stating isometric opens so, the box says so, and the box turns any view either way.
                LayoutDocument(layout, presentation.copy(views = listOf(LayoutView("Corner", projection = ViewProjection.ISOMETRIC))))
                    .write(file)
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 15_000))
                panel.refreshChangedLayout(activeReloaded = false)
                panel.selectViewForTest(1)
                assertEquals("Corner", canvas.shownView.name)
                assertTrue(canvas.isometric && panel.isometricTickedForTest(), "the isometric view is drawn and ticked")
                assertTrue(panel.turnEnabledForTest(), "an isometric view can be turned")
                panel.clickTurnForTest(clockwise = true)
                assertEquals(ksl.app.animation.layout.ViewCorner.NORTH_EAST, canvas.shownView.seenFrom, "a turn right sees it from the next corner")
                assertEquals(ksl.app.animation.layout.ViewCorner.NORTH_EAST, panel.exportedPresentationForTest().views.first().corner,
                    "an exported page opens from the corner on screen")
                panel.clickTurnForTest(clockwise = false)
                assertEquals(null, canvas.shownView.corner, "and a turn left brings it back to the usual corner")
                panel.clickIsometricForTest()
                assertTrue(!panel.turnEnabledForTest(), "a plan has no corner to turn to")
                assertTrue(!canvas.isometric && canvas.shownView.projection == ViewProjection.PLAN, "unticked, the view is drawn in plan")
                panel.selectViewForTest(0)
                assertTrue(!canvas.isometric && !panel.isometricTickedForTest(), "the whole layout opens in plan")
                panel.clickIsometricForTest()
                assertTrue(canvas.isometric, "ticked, the whole layout is drawn isometric")
                assertEquals(ViewProjection.ISOMETRIC, panel.exportedPresentationForTest().views.first().projection,
                    "an exported page opens on the projection on screen")

                // A layout with no views turned to another corner: the page is told the corner through a view.
                LayoutDocument(layout, ksl.app.animation.layout.LayoutPresentation()).write(file)
                Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 20_000))
                panel.refreshChangedLayout(activeReloaded = false)
                if (!canvas.isometric) panel.clickIsometricForTest()
                panel.clickTurnForTest(clockwise = true)
                assertEquals(ksl.app.animation.layout.ViewCorner.NORTH_EAST, panel.exportedPresentationForTest().views.firstOrNull()?.corner,
                    "an exported page opens from the corner on screen, though the layout has no views")

            }
        } finally {
            c.close()
        }
    }
}

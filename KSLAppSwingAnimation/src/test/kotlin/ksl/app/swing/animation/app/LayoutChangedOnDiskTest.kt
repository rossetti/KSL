package ksl.app.swing.animation.app

import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.ResourceLayoutElement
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
import kotlin.test.assertNull

/**
 * A layout open in the app follows its file when something else rewrites it, as the server's layout tools do for
 * an agent working with the modeler: it is noticed, reloaded, and a change kept over is not raised again; and a
 * replay showing a saved layout file redraws with the new file in place. Headless.
 */
class LayoutChangedOnDiskTest {

    @TempDir
    lateinit var tempRoot: Path

    private val builder = object : ModelBuilderIfc {
        override fun build(modelConfiguration: Map<String, String>?, experimentRunParameters: ExperimentRunParametersIfc?): Model =
            Model("TRDisk").apply {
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

    /** Rewrites [file] as another program would, with one more resource than [layout] has. */
    private fun rewriteWithAnotherResource(file: Path, layout: AnimationLayout, name: String) {
        val more = layout.copy(resources = layout.resources + ResourceLayoutElement(name, LayoutPoint(300.0, 300.0)))
        if (file.toString().endsWith(".json")) more.writeToFile(file) else more.writeTomlToFile(file)
    }

    @Test
    fun `an outside change is noticed, reloaded, and not raised again once kept over`() {
        val c = AnimationAppController("Anim", builder).apply { workspaceOverride = Files.createTempDirectory(tempRoot, "ws") }
        try {
            c.newBlankLayout()
            c.addLayoutElement(ElementKind.RESOURCE, "Test1")
            val file = c.layoutsDir.resolve("shared.lay.toml")
            c.saveLayout(file)
            assertNull(c.layoutChangedOnDisk(), "the app's own save is not an outside change")

            rewriteWithAnotherResource(file, c.layout.value!!, "Test2")
            assertEquals(file, c.layoutChangedOnDisk())
            c.reloadLayout()
            assertEquals(listOf("Test1", "Test2"), c.layout.value!!.resources.map { it.resourceName })
            assertNull(c.layoutChangedOnDisk())
            assertEquals(false, c.layoutDirty.value)

            rewriteWithAnotherResource(file, c.layout.value!!, "Test3")
            c.acknowledgeLayoutOnDisk()
            assertNull(c.layoutChangedOnDisk(), "a change the user kept their edits over is not raised again")
        } finally {
            c.close()
        }
    }

    @Test
    fun `a replay of a saved layout file redraws when the file changes`() {
        val c = AnimationAppController("Anim", builder).apply { workspaceOverride = Files.createTempDirectory(tempRoot, "ws") }
        try {
            c.submit()
            assertIs<RunResult.Completed>(runBlocking { withTimeout(60_000) { c.lastResult.filterNotNull().first() } })
            val trace = c.lastTraceFile.value!!
            c.newBlankLayout()
            c.addLayoutElement(ElementKind.RESOURCE, "Test1")
            val file = c.layoutsDir.resolve("mini.lay.json")
            c.saveLayout(file)
            val layout = c.layout.value!!

            val (before, after) = onEdt {
                val panel = ReplayPanel(c)
                panel.loadTraceForTest(trace)
                panel.selectSavedLayoutForTest("mini.lay.json")
                val before = panel.renderedLayoutSizeForTest()
                rewriteWithAnotherResource(file, layout, "Test2")
                panel.refreshChangedLayout(activeReloaded = false)
                before to panel.renderedLayoutSizeForTest()
            }
            assertEquals(before.first + 1, after.first, "the replay draws the rewritten file's extra resource")

            // A layout picked but not loaded is not drawn by a refresh; the replay keeps the layout it shows.
            val (shown, refreshed) = onEdt {
                val panel = ReplayPanel(c)
                panel.loadTraceForTest(trace)
                panel.selectAutoLayoutForTest()
                val shown = panel.renderedLayoutSizeForTest()
                panel.pickSavedLayoutForTest("mini.lay.json")
                panel.refreshChangedLayout(activeReloaded = true)
                shown to panel.renderedLayoutSizeForTest()
            }
            assertEquals(shown, refreshed, "a picked but unloaded layout is not drawn")
        } finally {
            c.close()
        }
    }
}

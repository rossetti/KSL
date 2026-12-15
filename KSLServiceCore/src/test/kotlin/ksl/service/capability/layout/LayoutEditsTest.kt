package ksl.service.capability.layout

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.BarDisplayElement
import ksl.app.animation.layout.ClockDisplayElement
import ksl.app.animation.layout.HistogramDisplayElement
import ksl.app.animation.layout.PlotDisplayElement
import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.layout.StorageLayoutElement
import ksl.app.animation.layout.StorageStyle
import ksl.app.animation.layout.labelFor
import ksl.service.store.DocumentStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Edit operations change only what they name, all or none, and say what they changed. */
class LayoutEditsTest {

    private val clinic = AnimationLayout(
        queues = listOf(QueueLayoutElement("Doctor:Q", LayoutPoint(100.0, 100.0), growthDegrees = 180.0)),
        resources = listOf(ResourceLayoutElement("Doctor", LayoutPoint(160.0, 100.0))),
        storages = listOf(StorageLayoutElement("Recovery", LayoutPoint(300.0, 100.0))),
    )

    private fun ops(json: String): JsonArray = Json.parseToJsonElement(json).jsonArray

    @Test
    fun eachOperationChangesWhatItNamesAndSaysSo() {
        val out = LayoutEdits.apply(clinic, ops("""[
            {"op": "move", "kind": "resource", "name": "Doctor", "x": 200, "y": 120},
            {"op": "label", "kind": "queue", "name": "Doctor:Q", "text": "Waiting"},
            {"op": "queue", "name": "Doctor:Q", "maxShown": 5},
            {"op": "storage", "name": "Recovery", "style": "pile"},
            {"op": "title", "title": "Clinic"}
        ]"""))
        val l = out.layout
        assertEquals(LayoutPoint(200.0, 120.0), l.resources.single().position)
        assertEquals("Waiting", l.labelFor(ElementKind.QUEUE, "Doctor:Q")!!.text)
        assertEquals(5, l.queues.single().maxShown)
        assertEquals(180.0, l.queues.single().growthDegrees, "a value left out keeps what the layout had")
        assertEquals(StorageStyle.PILE, l.storages.single().style)
        assertEquals("Clinic", l.title)
        assertEquals(5, out.changes.size)
        assertEquals("moved resource Doctor from (160, 100) to (200, 120)", out.changes[0])
    }

    @Test
    fun aListWithOneBadOperationChangesNothing() {
        val e = assertFailsWith<LayoutEditException> {
            LayoutEdits.apply(clinic, ops("""[
                {"op": "move", "kind": "resource", "name": "Doctor", "x": 1, "y": 1},
                {"op": "move", "kind": "resource", "name": "Nurse", "x": 1, "y": 1}
            ]"""))
        }
        assertEquals(1, e.index)
        assertTrue("Nurse" in e.message!!)
    }

    @Test
    fun aLabelEditKeepsWhatItDoesNotName() {
        val once = LayoutEdits.apply(clinic, ops("""[{"op": "label", "kind": "queue", "name": "Doctor:Q", "text": "Waiting", "dx": 8}]""")).layout
        val twice = LayoutEdits.apply(once, ops("""[{"op": "label", "kind": "queue", "name": "Doctor:Q", "visible": false}]""")).layout
        val label = twice.labelFor(ElementKind.QUEUE, "Doctor:Q")!!
        assertEquals("Waiting", label.text)
        assertEquals(8.0, label.dx)
        assertEquals(false, label.visible)
    }

    @Test
    fun displaysAndTheClockKeepWhatAnEditDoesNotName() {
        val shown = clinic.copy(
            histograms = listOf(HistogramDisplayElement("Wait", LayoutPoint(10.0, 10.0), bins = 7, discrete = true, color = "#ff0000")),
            bars = listOf(BarDisplayElement("Util", LayoutPoint(10.0, 200.0), maxValue = 1.0, color = "#00ff00")),
            plots = listOf(PlotDisplayElement("NumInQ", LayoutPoint(10.0, 300.0), windowDuration = 60.0)),
            clocks = listOf(ClockDisplayElement(LayoutPoint(5.0, 5.0), label = null)),
        )
        val l = LayoutEdits.apply(shown, ops("""[
            {"op": "display", "kind": "response", "name": "Wait", "display": "histogram", "x": 50, "y": 60},
            {"op": "display", "kind": "response", "name": "Util", "display": "bar", "x": 50, "y": 250},
            {"op": "plot", "name": "NumInQ", "window": null},
            {"op": "clock", "x": 20}
        ]""")).layout
        val h = l.histograms.single()
        assertEquals(LayoutPoint(50.0, 60.0), h.position)
        assertEquals(listOf(7, true, "#ff0000"), listOf(h.bins, h.discrete, h.color), "moving a histogram keeps its form")
        assertEquals(listOf(1.0, "#00ff00"), l.bars.single().let { listOf(it.maxValue, it.color) }, "moving a bar keeps its style")
        assertNull(l.plots.single().windowDuration, "null clears a plot's window")
        assertNull(l.clocks.single().label, "a hidden clock label stays hidden")
        assertEquals(20.0, l.clocks.single().position.x)
    }

    @Test
    fun editsThatWouldShowNothingOrGuessAreRefused() {
        val e1 = assertFailsWith<LayoutEditException> {
            LayoutEdits.apply(clinic, ops("""[{"op": "label", "kind": "response", "name": "Wait", "text": "W"}]"""))
        }
        assertTrue("no element label" in e1.message!!, e1.message)
        val e2 = assertFailsWith<LayoutEditException> {
            LayoutEdits.apply(clinic, ops("""[{"op": "entityStyle", "type": "Truck", "size": 14}]"""))
        }
        assertTrue("color" in e2.message!!, e2.message)
    }

    @Test
    fun badValuesAreRefusedWithTheReason() {
        for ((json, words) in listOf(
            """[{"op": "spin"}]""" to "unknown op",
            """[{"op": "move", "kind": "conveyor", "name": "Belt", "x": 1, "y": 1}]""" to "cannot be edited",
            """[{"op": "storage", "name": "Recovery", "style": "heap"}]""" to "unknown storage style",
            """[{"op": "stateColor", "state": "Busy", "color": "red"}]""" to "colour",
            """[{"op": "queue", "name": "Doctor:Q", "maxShown": "many"}]""" to "whole number",
            """[{"op": "add", "kind": "resource", "name": "Doctor", "x": 1, "y": 1}]""" to "already placed",
        )) {
            val e = assertFailsWith<LayoutEditException>(json) { LayoutEdits.apply(clinic, ops(json)) }
            assertTrue(words in e.message!!, "${e.message} should say '$words'")
        }
    }
}

/** A model's working layout is the app's file; versions are named copies that can be restored. */
class LayoutWorkbenchTest {

    private val root = Files.createTempDirectory("workbench")
    private val bench = LayoutWorkbench({ root.resolve("ws") }, DocumentStore(root.resolve("docs")))
    private val layout = AnimationLayout(title = "First", queues = listOf(QueueLayoutElement("Q", LayoutPoint(1.0, 2.0))))

    @Test
    fun aBareSaveKeepsWhatNamesAShapeOnlyWhileTheShapesAreTheSame() {
        val image = ksl.app.animation.layout.BackgroundElement(
            ksl.app.animation.layout.BackgroundKind.IMAGE, listOf(LayoutPoint(0.0, 0.0), LayoutPoint(10.0, 10.0)), imageRef = "floor.png"
        )
        val note = ksl.app.animation.layout.BackgroundElement(ksl.app.animation.layout.BackgroundKind.TEXT, listOf(LayoutPoint(5.0, 5.0)), text = "Note")
        val first = ksl.app.animation.layout.MemberRef(ksl.app.animation.layout.MemberKind.BACKGROUND, "0")
        val turned = ksl.app.animation.layout.LayoutPresentation(
            appearance = listOf(ksl.app.animation.layout.ElementAppearance(first.kind, first.name, rotation = 30.0)), worldScale = 0.1,
        )
        bench.writeDocument("M", "main", ksl.app.animation.layout.LayoutDocument(layout.copy(background = listOf(image)), turned))
        bench.write("M", "main", layout.copy(title = "Retitled", background = listOf(image)))
        assertEquals(turned, bench.readDocument("M", "main").presentation, "the same shapes keep their appearance")
        bench.write("M", "main", layout.copy(background = listOf(note, image)))
        val after = bench.readDocument("M", "main").presentation
        assertNull(after.appearanceOf(first), "the turn named the image, which is no longer the first shape")
        assertEquals(0.1, after.worldScale)
    }

    @Test
    fun theWorkingLayoutIsTheFileTheAppOpens() {
        val file = bench.write("MM 1", "main", layout)
        assertEquals(root.resolve("ws/KSLAnimation/MM_1/layouts/main.lay.toml"), file)
        assertEquals(layout, bench.read("MM 1", "main"))
        assertEquals(listOf("main"), bench.layouts("MM 1"))
    }

    @Test
    fun aJsonLayoutStaysJson() {
        val dir = Files.createDirectories(bench.layoutsDir("M"))
        layout.writeToFile(dir.resolve("main.lay.json"))
        bench.write("M", "main", layout.copy(title = "Second"))
        assertEquals("Second", AnimationLayout.fromJson(Files.readString(dir.resolve("main.lay.json"))).title)
        assertTrue(!Files.exists(dir.resolve("main.lay.toml")))
    }

    @Test
    fun aVersionCanBeRestored() {
        bench.write("M", "main", layout)
        bench.saveVersion("M", "main", "v1")
        bench.write("M", "main", layout.copy(title = "Worse"))
        assertEquals(listOf("v1"), bench.versions("M", "main").map { it.name })
        bench.restore("M", "main", "v1")
        assertEquals("First", bench.read("M", "main").title)
    }

    @Test
    fun namesThatCouldReachAnotherFileAreRefused() {
        for (name in listOf("../x", "a/b", ".hidden", "a\\b", "")) {
            assertFailsWith<IllegalArgumentException>(name) { bench.write("M", name, layout) }
        }
        assertFailsWith<IllegalArgumentException> { bench.restore("M", "main", "nope") }
        assertEquals(root.resolve("ws/KSLAnimation/__/layouts"), bench.layoutsDir(".."), "a model named '..' stays in its folder")
    }

    @Test
    fun versionsOfDifferentModelsAndLayoutsNeverShareAKey() {
        val pairs = listOf("a-" to "x", "a" to "-x", "a--b" to "c", "a" to "b")
        for ((m, n) in pairs) bench.write(m, n, layout.copy(title = "$m|$n"))
        for ((m, n) in pairs) bench.saveVersion(m, n, "v")
        bench.write("M", "x-", layout); bench.saveVersion("M", "x-", "v")
        bench.write("M", "x", layout); bench.saveVersion("M", "x", "-v")
        for ((m, n) in pairs) {
            assertEquals(listOf("v"), bench.versions(m, n).map { it.name }, "$m / $n")
            bench.write(m, n, layout); bench.restore(m, n, "v")
            assertEquals("$m|$n", bench.read(m, n).title)
        }
        assertEquals(listOf("v"), bench.versions("M", "x-").map { it.name })
        assertEquals(listOf("-v"), bench.versions("M", "x").map { it.name })
    }

    @Test
    fun aVersionNamedAgainInAnotherCaseIsListedAsNamedNow() {
        bench.write("M", "main", layout)
        bench.saveVersion("M", "main", "Final")
        assertEquals("FINAL", bench.saveVersion("M", "main", "FINAL").name)
        val names = bench.versions("M", "main").map { it.name }.sorted()
        // One file under the new spelling where the file system ignores case; two versions where it does not.
        val probe = Files.createTempFile(root, "Case", ".t")
        val ignoresCase = Files.exists(probe.resolveSibling(probe.fileName.toString().lowercase()))
        assertEquals(if (ignoresCase) listOf("FINAL") else listOf("FINAL", "Final"), names)
    }

    @Test
    fun namesTooLongToKeepAVersionUnderAreRefusedPlainly() {
        val long = "a b ".repeat(27).trim() // 107 characters, 53 of them spaces
        bench.write("M", long, layout)
        val e = assertFailsWith<IllegalArgumentException> { bench.saveVersion("M", long, "the version before the change") }
        assertTrue("too long" in e.message!!, e.message)
    }

    @Test
    fun layoutsSavedFromTheAppUnderAnyNameAreListedAndOpened() {
        val dir = Files.createDirectories(bench.layoutsDir("M"))
        layout.writeTomlToFile(dir.resolve("My Layout.lay.toml"))
        layout.writeTomlToFile(dir.resolve("v2--final.lay.toml"))
        assertEquals(listOf("My Layout", "v2--final"), bench.layouts("M"))
        for (name in bench.layouts("M")) {
            assertEquals(layout, bench.read("M", name))
            bench.saveVersion("M", name, "kept")
            assertEquals(listOf("kept"), bench.versions("M", name).map { it.name })
        }
    }
}

package ksl.service.capability.layout

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import ksl.app.animation.layout.AnimationLayout
import ksl.app.animation.layout.BackgroundElement
import ksl.app.animation.layout.BackgroundKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.layout.LayoutDocument
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.MemberRef
import ksl.app.animation.layout.TimeWindow
import ksl.app.animation.layout.ViewCorner
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.layout.WorldRect
import ksl.app.animation.layout.validate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The edit operations on a layout's layers, areas and views. */
class PresentationEditOpsTest {

    private val layout = AnimationLayout(
        queues = listOf(QueueLayoutElement("Nurse:Q", LayoutPoint(100.0, 100.0))),
        resources = listOf(ResourceLayoutElement("Nurse", LayoutPoint(150.0, 100.0)), ResourceLayoutElement("Clerk", LayoutPoint(400.0, 100.0))),
        background = listOf(BackgroundElement(BackgroundKind.TEXT, listOf(LayoutPoint(10.0, 10.0)), text = "Floor")),
    )
    private val nurse = MemberRef(MemberKind.RESOURCE, "Nurse")
    private val line = MemberRef(MemberKind.QUEUE, "Nurse:Q")

    private fun ops(json: String): JsonArray = Json.parseToJsonElement(json).jsonArray

    private val authored = ops(
        """[
        {"op":"layer","name":"Staff","members":[{"kind":"resource","name":"Nurse"},{"kind":"resource","name":"Clerk"}]},
        {"op":"layer","name":"Notes","members":[{"kind":"background","name":"0"}],"visible":false},
        {"op":"area","name":"Clinic","members":[{"kind":"resource","name":"Nurse"},{"kind":"queue","name":"Nurse:Q"}],
            "boundary":{"minX":50,"minY":50,"maxX":200,"maxY":150},"title":"Nurse station","outlined":true},
        {"op":"area","name":"Desk","members":[{"kind":"resource","name":"Clerk"}],"parent":"Clinic"},
        {"op":"view","name":"Morning","area":"Clinic","hiddenLayers":["Notes"],"collapsedAreas":["Desk"],"start":0,"end":240}
        ]"""
    )

    @Test
    fun `layers, areas and views are made, and the result is valid`() {
        val out = LayoutEdits.apply(LayoutDocument(layout), authored)
        val p = out.document.presentation
        assertEquals(5, out.changes.size)
        assertEquals(listOf("Staff", "Notes"), p.layers.map { it.name })
        assertEquals(false, p.layer("Notes")!!.visible)
        assertEquals(listOf(nurse, line), p.area("Clinic")!!.members)
        assertEquals(WorldRect(50.0, 50.0, 200.0, 150.0), p.area("Clinic")!!.boundary)
        assertEquals("Clinic", p.area("Desk")!!.parent)
        val view = p.view("Morning")!!
        assertEquals(TimeWindow(0.0, 240.0), view.timeWindow)
        assertEquals(listOf("Desk"), view.collapsedAreas)
        assertEquals(emptyList(), p.validate(layout))
    }

    @Test
    fun `removing things keeps nothing naming them`() {
        val made = LayoutEdits.apply(LayoutDocument(layout), authored).document
        val out = LayoutEdits.apply(
            made, ops(
                """[{"op":"remove","kind":"resource","name":"Clerk"},
                    {"op":"removeLayer","name":"Notes"},
                    {"op":"takeOut","members":[{"kind":"queue","name":"Nurse:Q"}]},
                    {"op":"removeArea","name":"Clinic"}]"""
            )
        ).document
        val p = out.presentation
        assertEquals(listOf(nurse), p.layer("Staff")!!.members, "a removed element leaves its layer")
        assertEquals(emptyList(), p.area("Desk")!!.members, "and its area")
        assertNull(p.area("Desk")!!.parent, "an area's sub-areas move up when it is removed")
        val view = p.view("Morning")!!
        assertEquals(emptyList(), view.hiddenLayers)
        assertNull(view.area)
        assertEquals(WorldRect(50.0, 50.0, 200.0, 150.0), view.frame, "the view frames the place the area covered")
        assertEquals(emptyList(), p.validate(out.layout))
    }

    @Test
    fun `a view frames a rectangle or an area, not both`() {
        val made = LayoutEdits.apply(LayoutDocument(layout), authored).document
        val framed = LayoutEdits.apply(made, ops("""[{"op":"view","name":"Morning","frame":{"minX":0,"minY":0,"maxX":10,"maxY":10}}]""")).document
        assertNull(framed.presentation.view("Morning")!!.area, "a frame given replaces the area framed")
        val back = LayoutEdits.apply(framed, ops("""[{"op":"view","name":"Morning","area":"Clinic"}]""")).document
        assertNull(back.presentation.view("Morning")!!.frame, "and an area given replaces the frame")
        assertEquals(emptyList(), back.presentation.validate(layout))
        val empty = ksl.app.animation.layout.LayoutPresentation(views = listOf(ksl.app.animation.layout.LayoutView("V", timeWindow = TimeWindow(5.0, 5.0))))
        assertEquals(1, empty.validate(layout).size, "an empty part of the run is refused by validation as by the edit")
    }

    @Test
    fun `a view is seen from above or from one corner`() {
        val doc = LayoutDocument(layout)
        fun view(d: LayoutDocument) = d.presentation.view("V")!!
        val corner = LayoutEdits.apply(doc, ops("""[{"op":"view","name":"V","projection":"isometric","corner":"north-west"}]""")).document
        assertEquals(ViewProjection.ISOMETRIC, view(corner).projection)
        assertEquals(ViewCorner.NORTH_WEST, view(corner).corner)
        val framed = LayoutEdits.apply(corner, ops("""[{"op":"view","name":"V","frame":{"minX":0,"minY":0,"maxX":10,"maxY":10}}]""")).document
        assertEquals(ViewCorner.NORTH_WEST, view(framed).corner, "changing the framing keeps the corner")
        val turned = LayoutEdits.apply(framed, ops("""[{"op":"view","name":"V","corner":"south-west"}]""")).document
        assertEquals(ViewCorner.SOUTH_WEST, view(turned).corner, "an isometric view is turned by its corner alone")
        val home = LayoutEdits.apply(turned, ops("""[{"op":"view","name":"V","corner":"south-east"}]""")).document
        assertNull(view(home).corner, "the south-east corner is stored as no corner, so the file is as before")
        assertEquals(ViewCorner.SOUTH_EAST, view(home).seenFrom)
        val plan = LayoutEdits.apply(corner, ops("""[{"op":"view","name":"V","projection":"plan"}]""")).document
        assertEquals(ViewProjection.PLAN, view(plan).projection)
        assertNull(view(plan).corner, "a plan has no corner")
        assertEquals(emptyList(), plan.presentation.validate(layout))
        // A plan view in a file may still carry a corner from when it was isometric: made isometric again with no
        // corner given, it is seen from the default corner, as the tool says, not from the forgotten one.
        val stale = LayoutDocument(layout, ksl.app.animation.layout.LayoutPresentation(views = listOf(
            ksl.app.animation.layout.LayoutView("V", projection = ViewProjection.PLAN, corner = ViewCorner.NORTH_WEST))))
        val again = LayoutEdits.apply(stale, ops("""[{"op":"view","name":"V","projection":"isometric"}]""")).document
        assertNull(view(again).corner)
    }

    @Test
    fun `a corner is refused for a plan, and an unknown projection or corner is refused`() {
        val doc = LayoutDocument(layout)
        for (b in listOf(
            """[{"op":"view","name":"V","corner":"north-east"}]""",
            """[{"op":"view","name":"V","projection":"plan","corner":"north-east"}]""",
            """[{"op":"view","name":"V","projection":"sideways"}]""",
            """[{"op":"view","name":"V","projection":"isometric","corner":"up"}]""",
        )) assertFailsWith<LayoutEditException>(b) { LayoutEdits.apply(doc, ops(b)) }
        val unknown = assertFailsWith<LayoutEditException> {
            LayoutEdits.apply(doc, ops("""[{"op":"view","name":"V","projection":"isometric","corner":"up"}]"""))
        }
        assertTrue("south-east" in unknown.message!!, "the choices are named as they are written: ${unknown.message}")
    }

    @Test
    fun `an operation naming what is not there changes nothing`() {
        val doc = LayoutDocument(layout)
        val bad = listOf(
            """[{"op":"layer","name":"L","members":[{"kind":"resource","name":"Nobody"}]}]""",
            """[{"op":"layer","name":"L","members":[{"kind":"widget","name":"Nurse"}]}]""",
            """[{"op":"area","name":"A","parent":"Nowhere"}]""",
            """[{"op":"area","name":"A"},{"op":"area","name":"B","parent":"A"},{"op":"area","name":"A","parent":"B"}]""",
            """[{"op":"view","name":"V","hiddenLayers":["Nope"]}]""",
            """[{"op":"view","name":"V","start":5}]""",
            """[{"op":"view","name":"V","frame":{"minX":5,"minY":0,"maxX":1,"maxY":1}}]""",
            """[{"op":"removeView","name":"V"}]""",
        )
        for (b in bad) {
            assertFailsWith<LayoutEditException>(b) { LayoutEdits.apply(doc, ops(b)) }
        }
        assertTrue(LayoutEdits.apply(doc, ops("""[{"op":"view","name":"V","start":1,"end":2}]""")).document.presentation.view("V") != null)
    }

    @Test
    fun `an appearance is set, changed field by field, refused when its kind does not take it, and cleared`() {
        val set = LayoutEdits.apply(
            LayoutDocument(layout), ops(
                """[{"op":"appearance","kind":"resource","name":"Nurse","height":1.2,"rotation":90,"busyAsset":"desk-busy"},
                    {"op":"appearance","kind":"resource","name":"Nurse","rotation":45},
                    {"op":"worldScale","metres":0.05}]"""
            )
        )
        val look = set.document.presentation.appearanceOf(nurse)!!
        assertEquals(1.2, look.height, "a field left out keeps its value")
        assertEquals(45.0, look.rotation)
        assertEquals("desk-busy", look.busyAsset)
        assertEquals(0.05, set.document.presentation.worldScale)
        assertTrue(set.changes[0].contains("height, rotation, busyAsset"), set.changes[0])

        for ((bad, why) in listOf(
            """{"op":"appearance","kind":"queue","name":"Nurse:Q","height":1.0}""" to "takes no height",
            """{"op":"appearance","kind":"queue","name":"Nurse:Q","asset":"line"}""" to "takes no asset",
            """{"op":"appearance","kind":"resource","name":"Clerk","rotation":"left"}""" to "must be a number",
            """{"op":"appearance","kind":"background","name":"0","rotation":10}""" to "takes no rotation",
            """{"op":"appearance","kind":"resource","name":"Nurse","height":0}""" to "above 0",
            """{"op":"appearance","kind":"resource","name":"Nurse","asset":" "}""" to "must name an asset",
            """{"op":"appearance","kind":"resource","name":"Ghost","height":1}""" to "has no resource Ghost",
            """{"op":"worldScale","metres":-1}""" to "above 0",
            """{"op":"worldScale"}""" to "missing 'metres'",
        )) {
            val e = assertFailsWith<LayoutEditException>(bad) { LayoutEdits.apply(set.document, ops("[$bad]")) }
            assertTrue(why in e.message!!, "$bad: ${e.message}")
        }

        val cleared = LayoutEdits.apply(
            set.document, ops(
                """[{"op":"appearance","kind":"resource","name":"Nurse","height":null,"rotation":null,"busyAsset":null},
                    {"op":"worldScale","metres":null}]"""
            )
        ).document.presentation
        assertNull(cleared.appearanceOf(nurse), "an appearance left with nothing is removed")
        assertNull(cleared.worldScale)
        assertTrue(cleared.isEmpty)

        val removed = LayoutEdits.apply(set.document, ops("""[{"op":"remove","kind":"resource","name":"Nurse"}]""")).document
        assertNull(removed.presentation.appearanceOf(nurse), "a removed element's appearance goes with it")
    }
}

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
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.layout.ElementAppearance
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.LayoutView
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.layout.ViewCorner
import ksl.app.animation.layout.ViewProjection
import ksl.app.animation.replay.ReplayModel
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The isometric view: the floor seen from above one corner, resources standing up as blocks drawn back to front,
 * the floor's pictures and notes lying on it, and a projection the view states or a viewer asks for.
 */
class IsometricSceneTest {

    private fun close(expected: Double, actual: Double, what: String = "") =
        assertTrue(abs(expected - actual) < 1e-9, "$what: expected $expected, was $actual")

    private fun lines(vararg json: String): List<AnimationEvent> = json.map { AnimationEvent.decodeFromLine(it) }

    private val desk = AnimationLayout(
        width = 400.0, height = 200.0,
        objectClasses = listOf(ObjectClassDefinition("Patient", LayoutShape.CIRCLE, "#1f77b4", 10.0)),
        resources = listOf(ResourceLayoutElement("Desk", LayoutPoint(200.0, 100.0), size = 20.0)),
        background = listOf(
            BackgroundElement(BackgroundKind.IMAGE, listOf(LayoutPoint(0.0, 0.0), LayoutPoint(100.0, 50.0)), imageRef = "floor.png"),
            BackgroundElement(BackgroundKind.TEXT, listOf(LayoutPoint(20.0, 180.0)), text = "Clinic floor"),
        ),
    )

    // Patient 1 is at the first of the desk's two units.
    private val oneBusy = lines(
        """{"event":"EntityCreated","simTime":0.0,"entityId":1,"entityType":"Patient"}""",
        """{"event":"SeizeQueued","simTime":0.0,"entityId":1,"resourceName":"Desk","queueName":"Desk:Q","amountRequested":1}""",
        """{"event":"SeizeAllocated","simTime":0.0,"entityId":1,"resourceName":"Desk","amountAllocated":1}""",
        """{"event":"ResourceStateChanged","simTime":0.0,"resourceName":"Desk","state":"Busy","busyUnits":1,"capacity":2}""",
    )

    private fun builder(
        views: List<LayoutView> = emptyList(),
        options: SceneOptions = SceneOptions(showLegend = false),
        appearance: List<ElementAppearance> = emptyList(),
    ): SceneBuilder {
        val presentation = LayoutPresentation(views = views, appearance = appearance)
        return SceneBuilder(
            ReplayModel.build(AnimationSource(desk, AnimationTraceHeader(), oneBusy)), options,
            presentation = presentation, view = presentation.initialView(),
        )
    }

    private val isometric = LayoutView("Corner", projection = ViewProjection.ISOMETRIC)

    /** The projection from the south-east corner, the one a view states none for. */
    private val se = IsoProjection()

    @Test
    fun theProjectionTurnsTheFloorAndCanBeUndone() {
        val (u, v) = se.project(1.0, 0.0)
        close(IsoProjection.C, u, "one step along x goes right")
        close(IsoProjection.S, v, "and down by half as much")
        close(IsoProjection.S * 2, se.v(1.0, 1.0), "a step along y goes down too")
        close(-IsoProjection.Z, se.v(0.0, 0.0, 1.0), "height goes up the screen")
        for ((x, y) in listOf(0.0 to 0.0, 120.0 to -35.0, -7.5 to 400.0)) {
            val (fx, fy) = se.floorPoint(se.u(x, y), se.v(x, y))
            close(x, fx, "x of ($x, $y)"); close(y, fy, "y of ($x, $y)")
        }
    }

    @Test
    fun planIsDrawnUnlessAViewOrTheViewerAsksForIsometric() {
        val plan = builder()
        assertEquals(ViewProjection.PLAN, plan.projection)
        assertTrue(plan.build(1.0).layer("objects") == null, "no views: the plan view, as always")
        assertTrue(plan.build(1.0).commandsOf("resources").any { it is DrawCmd.Rect })

        assertEquals(ViewProjection.ISOMETRIC, builder(listOf(isometric)).projection, "a view stating isometric is drawn so")
        assertTrue(builder(listOf(isometric)).build(1.0).layer("objects") != null)
        assertEquals(ViewProjection.ISOMETRIC, builder(options = SceneOptions(projection = ViewProjection.ISOMETRIC)).projection)
        assertEquals(
            ViewProjection.PLAN, builder(listOf(isometric), SceneOptions(projection = ViewProjection.PLAN)).projection,
            "the viewer's projection wins over the view's"
        )
    }

    @Test
    fun aResourceStandsUpAsBlocksDrawnBackToFront() {
        val b = builder(listOf(isometric), appearance = listOf(ElementAppearance(MemberKind.RESOURCE, "Desk", height = 30.0)))
        val objects = b.build(1.0).commandsOf("objects")
        // Each unit is a block 20 wide and 30 high; its top is its footprint raised by its height.
        fun topOf(cx: Double): List<Pair<Double, Double>> =
            listOf(cx - 10 to 90.0, cx + 10 to 90.0, cx + 10 to 110.0, cx - 10 to 110.0).map { (x, y) -> se.project(x, y, 30.0) }
        fun indexOfTop(cx: Double): Int = objects.indexOfFirst { c ->
            c is DrawCmd.Polyline && c.points.size == 4 && c.points.zip(topOf(cx)).all { (p, q) -> abs(p.first - q.first) < 1e-9 && abs(p.second - q.second) < 1e-9 }
        }
        val far = indexOfTop(190.0)
        val near = indexOfTop(210.0)
        assertTrue(far >= 0 && near >= 0, "both units' tops are drawn: $far, $near")
        assertTrue(far < near, "the unit nearer the viewer is drawn after the farther one")
        val sides = objects.subList(0, far).count { it is DrawCmd.Polyline && (it as DrawCmd.Polyline).fill != null }
        assertEquals(2, sides, "the far unit shows its two near sides before its top")
        val patient = objects.indexOfFirst { it !is DrawCmd.Polyline }
        assertTrue(patient in (far + 1) until near, "the patient stands on the far unit, drawn over it and under the near one")
        val shadows = b.build(1.0).commandsOf("resources").filterIsInstance<DrawCmd.Polyline>()
        assertEquals(2, shadows.size, "each block casts a shadow on the floor")
    }

    @Test
    fun theFloorsPicturesAndNotesLieOnIt() {
        val scene = builder(listOf(isometric)).build(1.0)
        val image = scene.commandsOf("background").filterIsInstance<DrawCmd.Image>().single()
        val (u, v) = se.project(0.0, 0.0)
        close(u, image.x); close(v, image.y)
        val skew = assertNotNull(image.skew, "the image is skewed onto the floor")
        val (ax, ay) = skew.map(1.0, 0.0)
        close(IsoProjection.C, ax, "its width runs along the floor's x"); close(IsoProjection.S, ay)
        val (bx, by) = skew.map(0.0, 1.0)
        close(-IsoProjection.C, bx, "its height along the floor's y"); close(IsoProjection.S, by)
        val note = scene.commandsOf("background").filterIsInstance<DrawCmd.Text>().single()
        assertNotNull(note.skew, "a note is written on the floor")
        close(se.u(20.0, 180.0), note.x); close(se.v(20.0, 180.0), note.y)
    }

    @Test
    fun labelsAreDrawnOverTheBlocksAndTheSceneFramesTheProjectedWorld() {
        val b = builder(listOf(isometric))
        val scene = b.build(1.0)
        val names = scene.layers.map { it.name }
        assertTrue(names.indexOf("labels") > names.indexOf("objects"), "labels over what stands up: $names")
        val label = scene.commandsOf("labels").filterIsInstance<DrawCmd.Text>().first()
        assertTrue(label.skew == null, "a label faces the viewer")
        val plan = builder().worldBounds()
        val box = scene.worldBounds
        val corners = listOf(plan.minX to plan.minY, plan.maxX to plan.minY, plan.maxX to plan.maxY, plan.minX to plan.maxY)
        for ((x, y) in corners) {
            val (cu, cv) = se.project(x, y)
            assertTrue(cu >= box.minX - 1e-9 && cu <= box.maxX + 1e-9 && cv >= box.minY - 1e-9 && cv <= box.maxY + 1e-9,
                "the floor's corner ($x, $y) is inside the framed world")
        }
        assertTrue(box.minY < se.v(plan.minX, plan.minY), "the framed world reaches above the floor, for what stands on it")
        val (fx, fy) = b.floorPointAt(se.u(200.0, 100.0), se.v(200.0, 100.0))
        close(200.0, fx, "a viewer finds the floor point under its pointer"); close(100.0, fy)
    }

    @Test
    fun nearerThingsAreDrawnLaterWhateverLayerTheyAreIn() {
        // The desk is in a layer, drawn over the things in none; the cart is in none, and stands nearer the viewer.
        val layout = desk.copy(movableResources = listOf(ksl.app.animation.layout.MovableResourceLayoutElement("Cart", position = LayoutPoint(240.0, 140.0), size = 10.0)))
        val presentation = LayoutPresentation(
            views = listOf(isometric),
            layers = listOf(ksl.app.animation.layout.LayoutLayer("Machines", members = listOf(ksl.app.animation.layout.MemberRef(MemberKind.RESOURCE, "Desk")))),
        )
        val scene = SceneBuilder(
            ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), oneBusy)), SceneOptions(showLegend = false),
            presentation = presentation, view = presentation.initialView(),
        ).build(1.0)
        val drawn = scene.layers.flatMap { l -> l.commands.map { l.name to it } }
        // A block's faces are opaque four-cornered fills; a shadow is see-through.
        val lastBlock = drawn.indexOfLast { (_, c) -> c is DrawCmd.Polyline && c.points.size == 4 && (c.fill?.a ?: 0) == 255 }
        val u = se.u(240.0, 140.0)
        val cart = drawn.indexOfFirst { (_, c) ->
            (c is DrawCmd.Glyph && abs(c.cx - u) < 1e-6) || (c is DrawCmd.Rect && abs(c.x - u) < 1e-6) || (c is DrawCmd.Circle && abs(c.cx - u) < 1e-6)
        }
        assertTrue(cart >= 0, "the cart is drawn")
        assertTrue(cart > lastBlock, "the cart, nearer, is drawn over the desk's blocks: cart $cart, last block $lastBlock, ${drawn.map { it.first }.distinct()}")
    }

    @Test
    fun theFramedWorldHoldsWhatStandsOnTheTallestThing() {
        // The desk at the back corner, so nothing else reaches higher; a patient 10 tall stands on its first unit,
        // 30 tall, so the top of the patient's glyph is 10 above the unit's top.
        val corner = desk.copy(resources = listOf(ResourceLayoutElement("Desk", LayoutPoint(10.0, 10.0), size = 20.0)), background = emptyList())
        val presentation = LayoutPresentation(views = listOf(isometric), appearance = listOf(ElementAppearance(MemberKind.RESOURCE, "Desk", height = 30.0)))
        val b = SceneBuilder(
            ReplayModel.build(AnimationSource(corner, AnimationTraceHeader(), oneBusy)), SceneOptions(showLegend = false),
            presentation = presentation, view = presentation.initialView(),
        )
        val patient = b.placedObjects(1.0).single { it.id == "entity/1" }
        val top = se.v(patient.x, patient.y, 30.0) - patient.width
        assertTrue(b.viewWorld().minY <= top + 1e-9, "the framed world reaches $top: ${b.viewWorld()}")
    }

    @Test
    fun turningThePictureToTheRightSeesItFromTheNextCornerRoundAndFourTurnsComeBack() {
        assertEquals(ViewCorner.NORTH_EAST, ViewCorner.SOUTH_EAST.turned(clockwise = true))
        assertEquals(ViewCorner.SOUTH_WEST, ViewCorner.SOUTH_EAST.turned(clockwise = false))
        for (corner in ViewCorner.entries) {
            var c = corner
            repeat(4) { c = c.turned(clockwise = true) }
            assertEquals(corner, c, "four turns right come back to $corner")
            assertEquals(corner, corner.turned(true).turned(false), "a turn right then left comes back to $corner")
        }
        // Turned to the right, the picture turns clockwise on the screen: the east now lies where the south did.
        val ne = IsoProjection(ViewCorner.NORTH_EAST)
        val (eu, ev) = ne.project(1.0, 0.0)
        val (su, sv) = se.project(0.0, 1.0)
        close(su, eu, "east goes where south was, across"); close(sv, ev, "and down")
    }

    @Test
    fun fromEveryCornerThePointerFindsTheFloorUnderItAndTheNearestCornerIsNearest() {
        val box = listOf(0.0 to 0.0, 400.0 to 0.0, 400.0 to 200.0, 0.0 to 200.0)
        val nearest = mapOf(
            ViewCorner.SOUTH_EAST to (400.0 to 200.0), ViewCorner.NORTH_EAST to (400.0 to 0.0),
            ViewCorner.NORTH_WEST to (0.0 to 0.0), ViewCorner.SOUTH_WEST to (0.0 to 200.0),
        )
        for (corner in ViewCorner.entries) {
            val p = IsoProjection(corner)
            for ((x, y) in listOf(0.0 to 0.0, 120.0 to -35.0, -7.5 to 400.0)) {
                val (fx, fy) = p.floorPoint(p.u(x, y), p.v(x, y))
                close(x, fx, "$corner: x of ($x, $y)"); close(y, fy, "$corner: y of ($x, $y)")
            }
            val near = box.maxBy { (x, y) -> p.depth(x, y) }
            assertEquals(nearest[corner], near, "seen from $corner, its own corner of the floor is the nearest")
            val lowest = box.maxBy { (x, y) -> p.v(x, y) }
            assertEquals(near, lowest, "and the nearest is drawn lowest on the screen")
        }
    }

    @Test
    fun seenFromTheOppositeCornerTheBlocksAreDrawnInTheOtherOrder() {
        val nw = isometric.withCorner(ViewCorner.NORTH_WEST)
        val b = builder(listOf(nw), appearance = listOf(ElementAppearance(MemberKind.RESOURCE, "Desk", height = 30.0)))
        val p = IsoProjection(ViewCorner.NORTH_WEST)
        val objects = b.build(1.0).commandsOf("objects")
        fun topOf(cx: Double): List<Pair<Double, Double>> =
            listOf(cx - 10 to 90.0, cx + 10 to 90.0, cx + 10 to 110.0, cx - 10 to 110.0).map { (x, y) -> p.project(x, y, 30.0) }
        fun indexOfTop(cx: Double): Int = objects.indexOfFirst { c ->
            c is DrawCmd.Polyline && c.points.size == 4 && c.points.zip(topOf(cx)).all { (q, r) -> abs(q.first - r.first) < 1e-9 && abs(q.second - r.second) < 1e-9 }
        }
        val west = indexOfTop(190.0)
        val east = indexOfTop(210.0)
        assertTrue(west >= 0 && east >= 0, "both units' tops are drawn from the north-west: $west, $east")
        assertTrue(east < west, "from the north-west the west unit is nearer, so drawn after the east one")
        val (fx, fy) = b.floorPointAt(p.u(200.0, 100.0), p.v(200.0, 100.0))
        close(200.0, fx, "the pointer finds the floor from this corner too"); close(100.0, fy)
    }

    @Test
    fun aViewSeenFromTheUsualCornerStatesNoneSoItsFileIsUnchanged() {
        assertEquals(null, isometric.withCorner(ViewCorner.SOUTH_EAST).corner)
        assertEquals(ViewCorner.SOUTH_EAST, isometric.seenFrom)
        val json = LayoutPresentation.json
        val plain = json.encodeToString(LayoutView.serializer(), isometric)
        assertTrue("corner" !in plain, "no corner written for the usual one: $plain")
        val turned = isometric.withCorner(ViewCorner.SOUTH_WEST)
        assertEquals(turned, json.decodeFromString(LayoutView.serializer(), json.encodeToString(LayoutView.serializer(), turned)))
    }

    @Test
    fun fromEveryCornerTheShadingTheShadowsAndTheDirectionsAgreeWithTheProjection() {
        val shadowOffsets = ArrayList<Pair<Double, Double>>()
        for (corner in ViewCorner.entries) {
            val p = IsoProjection(corner)
            // The two sides seen are those facing the viewer's corner, one on its right and one on its left.
            val normals = listOf(1.0 to 0.0, 0.0 to 1.0, -1.0 to 0.0, 0.0 to -1.0)
            val seen = normals.mapNotNull { (nx, ny) -> p.sideSeen(nx, ny)?.let { (nx to ny) to it } }
            assertEquals(2, seen.size, "$corner: two sides seen")
            assertEquals(setOf(true, false), seen.map { it.second }.toSet(), "$corner: one on the right, one on the left")
            for ((n, _) in seen) assertTrue(p.direction(n.first, n.second).second > 0.0, "$corner: a side seen faces down the screen, toward the viewer")
            for (r in listOf(0.0, 0.7, 2.0)) {
                // A heading, and a picture turned on the floor, go the way the projection takes a step along them.
                val (du, dv) = p.direction(kotlin.math.cos(r), kotlin.math.sin(r))
                close(kotlin.math.atan2(dv, du), p.heading(r), "$corner: heading $r")
                val (ax, ay) = p.floorSkew(r).map(1.0, 0.0)
                close(du, ax, "$corner: picture width at $r"); close(dv, ay)
                val (bu, bv) = p.direction(-kotlin.math.sin(r), kotlin.math.cos(r))
                val (bx, by) = p.floorSkew(r).map(0.0, 1.0)
                close(bu, bx, "$corner: picture height at $r"); close(bv, by)
            }
            // The blocks' shadows fall the same way on the screen from every corner.
            val scene = builder(listOf(isometric.withCorner(corner)), appearance = listOf(ElementAppearance(MemberKind.RESOURCE, "Desk", height = 30.0))).build(1.0)
            val shadows = scene.commandsOf("resources").filterIsInstance<DrawCmd.Polyline>().flatMap { it.points }
            val feet = listOf(190.0, 210.0).flatMap { cx -> listOf(cx - 10 to 90.0, cx + 10 to 90.0, cx + 10 to 110.0, cx - 10 to 110.0) }.map { (x, y) -> p.project(x, y) }
            shadowOffsets.add((shadows.map { it.first }.average() - feet.map { it.first }.average()) to (shadows.map { it.second }.average() - feet.map { it.second }.average()))
        }
        for ((u, v) in shadowOffsets) { close(shadowOffsets[0].first, u, "shadow across"); close(shadowOffsets[0].second, v, "shadow down") }
        assertTrue(shadowOffsets[0].first > 0.0, "the shadow falls to the right")
    }

    @Test
    fun aNoteOnTheFloorReadsTheRightWayUpFromEveryCorner() {
        for (corner in ViewCorner.entries) {
            val note = builder(listOf(isometric.withCorner(corner))).build(1.0).commandsOf("background").filterIsInstance<DrawCmd.Text>().single()
            val skew = assertNotNull(note.skew, "$corner: the note is written on the floor")
            val (ax, ay) = skew.map(1.0, 0.0)
            assertTrue(ax > 0.0 && ay > 0.0, "$corner: its line runs left to right, down the floor, not upside down")
            val p = IsoProjection(corner)
            close(p.u(20.0, 180.0), note.x, "$corner: it starts where its anchor is drawn"); close(p.v(20.0, 180.0), note.y)
        }
    }
}

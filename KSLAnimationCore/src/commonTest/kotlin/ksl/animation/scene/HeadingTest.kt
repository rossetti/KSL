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
import ksl.animation.GuidedPathIntersectionDef
import ksl.animation.GuidedPathLinkDef
import ksl.animation.GuidedTransporterDef
import ksl.app.animation.layout.GuidedTransporterLayoutElement
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.LocationLayoutElement
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.MotionSegment
import ksl.app.animation.replay.MotionTrack
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.replay.WorldPoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins which way things face: the direction of the motion that brought them where they are, held while they
 * rest, and drawn by turning the shapes that show a facing.
 */
class HeadingTest {

    private fun near(expected: Double, actual: Double?, what: String = "") {
        assertNotNull(actual, "$what: no heading")
        // Angles a whole turn apart are the same turn.
        val off = ((actual - expected) % (2 * PI) + 3 * PI) % (2 * PI) - PI
        assertTrue(abs(off) < 1e-9, "$what: expected $expected, was $actual")
    }

    private fun lines(vararg json: String): List<AnimationEvent> = json.map { AnimationEvent.decodeFromLine(it) }

    private fun builder(layout: AnimationLayout?, events: List<AnimationEvent>): SceneBuilder =
        SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events)))

    private fun segment(t0: Double, t1: Double, from: WorldPoint, to: WorldPoint, via: List<WorldPoint> = emptyList()) =
        MotionSegment(t0, t1, from.x, from.y, from.z, to.x, to.y, to.z, via)

    // ── the direction of a motion ───────────────────────────────────────────────────────────────────

    @Test
    fun aMoveFacesAlongItsSegment() {
        val track = MotionTrack().apply { add(segment(0.0, 10.0, WorldPoint(0.0, 0.0), WorldPoint(10.0, 30.0))) }
        near(kotlin.math.atan2(30.0, 10.0), track.headingAt(5.0), "steeply down the page, the world's y growing downward")
        near(kotlin.math.atan2(30.0, 10.0), track.headingAt(0.0), "it faces its way from the moment it sets off")
    }

    @Test
    fun aMoveAlongWaypointsFacesAlongTheLegItIsOn() {
        val track = MotionTrack().apply {
            add(segment(0.0, 20.0, WorldPoint(0.0, 0.0), WorldPoint(10.0, -10.0), via = listOf(WorldPoint(10.0, 0.0))))
        }
        near(0.0, track.headingAt(5.0), "east along the first leg")
        near(-PI / 2, track.headingAt(15.0), "then up the second")
    }

    @Test
    fun aLiftPartWayAlongAPathKeepsTheWayItWasGoing() {
        val track = MotionTrack().apply {
            add(segment(0.0, 30.0, WorldPoint(0.0, 0.0), WorldPoint(10.0, 10.0, 10.0),
                via = listOf(WorldPoint(10.0, 0.0), WorldPoint(10.0, 0.0, 10.0))))
        }
        near(0.0, track.headingAt(15.0), "going straight up after heading east, it still faces east")
        near(PI / 2, track.headingAt(29.0), "then down the page")
    }

    @Test
    fun aMoveFromAPlaceTheLayoutDoesNotPlaceGivesNoHeading() {
        // A name-based model's trace has no coordinates for a place the layout leaves out.
        val track = MotionTrack().apply {
            add(segment(0.0, 10.0, WorldPoint(Double.NaN, Double.NaN), WorldPoint(10.0, 0.0)))
        }
        assertNull(track.headingAt(5.0), "no direction from nowhere")
        assertNull(track.headingAt(20.0), "nor at rest after it")
        assertTrue(!track.isMovingAt(5.0))
    }

    @Test
    fun aThingAtRestKeepsTheHeadingItArrivedWith() {
        val track = MotionTrack().apply {
            add(segment(0.0, 10.0, WorldPoint(0.0, 0.0), WorldPoint(0.0, 10.0)))
            add(segment(20.0, 30.0, WorldPoint(0.0, 10.0), WorldPoint(0.0, 10.0)))     // a hold in place
            add(segment(40.0, 50.0, WorldPoint(0.0, 10.0), WorldPoint(0.0, 10.0, 5.0))) // a lift straight up
        }
        assertNull(track.headingAt(-1.0), "before it has moved it faces no way")
        near(PI / 2, track.headingAt(15.0), "after arriving")
        near(PI / 2, track.headingAt(25.0), "through a hold that goes nowhere")
        near(PI / 2, track.headingAt(45.0), "and a lift, which has no direction on the floor")
        near(PI / 2, track.headingAt(100.0), "and long after")
    }

    // ── what faces which way in a scene ─────────────────────────────────────────────────────────────

    private val walkers = AnimationLayout(
        objectClasses = listOf(
            ObjectClassDefinition("Walker", LayoutShape.TRIANGLE, "#1f77b4", 10.0),
            ObjectClassDefinition("Roller", LayoutShape.CIRCLE, "#2ca02c", 10.0),
        ),
        queues = listOf(QueueLayoutElement("Desk:Q", LayoutPoint(300.0, 200.0), growthDegrees = 90.0, spacing = 12.0)),
    )

    private val walking = lines(
        """{"event":"EntityCreated","simTime":0.0,"entityId":1,"entityType":"Walker"}""",
        """{"event":"EntityCreated","simTime":0.0,"entityId":2,"entityType":"Roller"}""",
        """{"event":"EntityCreated","simTime":0.0,"entityId":3,"entityType":"Walker"}""",
        """{"event":"MoveStarted","simTime":1.0,"entityId":1,"fromX":100.0,"fromY":100.0,"toX":100.0,"toY":0.0,"velocity":10.0,"duration":10.0,"arrivalTime":11.0,"fromZ":0.0,"toZ":0.0,"fromLocationName":null,"toLocationName":null}""",
        """{"event":"MoveStarted","simTime":1.0,"entityId":2,"fromX":100.0,"fromY":100.0,"toX":200.0,"toY":100.0,"velocity":10.0,"duration":10.0,"arrivalTime":11.0,"fromZ":0.0,"toZ":0.0,"fromLocationName":null,"toLocationName":null}""",
        """{"event":"SeizeQueued","simTime":2.0,"entityId":3,"resourceName":"Desk","queueName":"Desk:Q","amountRequested":1}""",
    )

    @Test
    fun anEntityFacesTheWayItWalksAndStillDoesWhenItStops() {
        val b = builder(walkers, walking)
        near(-PI / 2, b.placedObjects(5.0).single { it.id == "entity/1" }.heading, "walking up the page")
        near(-PI / 2, b.placedObjects(20.0).single { it.id == "entity/1" }.heading, "standing where it stopped")
        near(0.0, b.placedObjects(5.0).single { it.id == "entity/2" }.heading, "rolling east")
    }

    @Test
    fun aTriangleIsTurnedToPointWhereItFacesAndACircleIsNot() {
        val entities = builder(walkers, walking).build(5.0).commandsOf("entities").filterIsInstance<DrawCmd.Glyph>()
        val triangle = entities.single { it.shape == LayoutShape.TRIANGLE }
        near(0.0, triangle.rotation, "a triangle already points up the page, the way this one walks")
        assertEquals(0.0, entities.single { it.shape == LayoutShape.CIRCLE }.rotation, "a circle shows no facing")

        val east = builder(walkers, walking.map {
            if (it is AnimationEvent.EntityCreated && it.entityId == 2L) it.copy(entityType = "Walker") else it
        }).build(5.0).commandsOf("entities").filterIsInstance<DrawCmd.Glyph>()
        near(PI / 2, east.single { it.cy == 100.0 && it.cx > 100.0 }.rotation, "turned a quarter clockwise to point east")
    }

    @Test
    fun aWaitingEntityFacesTheHeadOfItsQueue() {
        // The line grows down the page from its head, so those in it face up the page.
        val waiting = builder(walkers, walking).placedObjects(5.0).single { it.id == "entity/3" }
        near(-PI / 2, waiting.heading, "toward the head")
        // A line growing east from its head faces west: a triangle turned three quarters clockwise.
        val east = walkers.copy(queues = walkers.queues.map { it.copy(growthDegrees = 0.0) })
        val glyph = builder(east, walking).build(5.0).commandsOf("queues").filterIsInstance<DrawCmd.Glyph>().single()
        near(3 * PI / 2, glyph.rotation)
    }

    @Test
    fun anEntityInServiceKeepsTheWayItWalkedIn() {
        val layout = walkers.copy(resources = listOf(ksl.app.animation.layout.ResourceLayoutElement("Desk", LayoutPoint(100.0, 0.0), size = 20.0)))
        val served = walking + lines(
            """{"event":"SeizeQueued","simTime":12.0,"entityId":1,"resourceName":"Desk","queueName":"Desk:Q","amountRequested":1}""",
            """{"event":"SeizeAllocated","simTime":12.0,"entityId":1,"resourceName":"Desk","amountAllocated":1}""",
        )
        near(-PI / 2, builder(layout, served).placedObjects(15.0).single { it.id == "entity/1" }.heading)
    }

    @Test
    fun aLayoutDrawnWithoutItsRunFacesNoWay() {
        assertTrue(builder(walkers, walking).placedObjects(5.0, static = true).all { it.heading == null })
    }

    // ── vehicles and belts ──────────────────────────────────────────────────────────────────────────

    private val net = AnimationEvent.GuidedPathDefined(
        simTime = 0.0, networkName = "Net", spaceName = "Floor",
        intersections = listOf(
            GuidedPathIntersectionDef("A", 0.0, 0.0),
            GuidedPathIntersectionDef("B", 100.0, 0.0),
            GuidedPathIntersectionDef("C", 100.0, 50.0),
        ),
        links = listOf(
            GuidedPathLinkDef("AB", "A", "B", numZones = 4, bidirectional = true),
            GuidedPathLinkDef("BC", "B", "C", numZones = 2),
        ),
        transporters = listOf(GuidedTransporterDef("Cart", vehicleName = "AGV1"))
    )

    private fun moved(t: Double, zone: String, link: String? = null, k: Int = 0) =
        AnimationEvent.GuidedTransporterMoved(t, "Cart", "Net", zone, link, k, spaceName = "Floor")

    @Test
    fun aTransporterFacesAlongTheLinkItTravelsAndEitherWayAlongATwoWayLink() {
        val events = listOf(
            net, moved(0.0, "A"), moved(10.0, "AB.Zone2", "AB", 2), moved(20.0, "B"),
            moved(30.0, "BC.Zone1", "BC", 1), moved(40.0, "B"), moved(50.0, "AB.Zone2", "AB", 2),
        )
        val layout = AnimationLayout(guidedTransporters = listOf(GuidedTransporterLayoutElement("Cart", shape = LayoutShape.TRIANGLE)))
        val b = builder(layout, events)
        fun heading(t: Double) = b.placedObjects(t).single { it.kind == ObjectKind.TRANSPORTER }.heading
        near(0.0, heading(5.0), "from A toward B")
        near(PI / 2, heading(25.0), "down the one-way link from B toward C")
        near(PI, heading(45.0) ?: Double.NaN, "back from B toward A")
        near(PI, heading(60.0), "and still so once it stops")
        val cart = b.build(5.0).commandsOf("transporters").filterIsInstance<DrawCmd.Glyph>().single()
        near(PI / 2, cart.rotation, "its triangle points along the link")
    }

    @Test
    fun aBeltsCellsLieAlongTheBelt() {
        val layout = AnimationLayout(
            locations = listOf(LocationLayoutElement("In", LayoutPoint(0.0, 0.0)), LocationLayoutElement("Out", LayoutPoint(10.0, 40.0)))
        )
        val events = listOf(
            AnimationEvent.ConveyorDefined(0.0, "Belt", listOf("In", "Out"), listOf(0, 4)),
            AnimationEvent.ConveyorItemMoved(1.0, 9, "Belt", 2),
        )
        val b = builder(layout, events)
        val cells = b.placedObjects(2.0).filter { it.kind == ObjectKind.CONVEYOR_CELL }
        val along = kotlin.math.atan2(40.0, 10.0)
        cells.forEach { near(along, it.heading, it.id) }
        val item = b.build(2.0).commandsOf("conveyors").filterIsInstance<DrawCmd.Rect>().single { it.fill != null }
        near(along, item.rotation, "the item sits square to the belt")
        assertTrue(item.centered, "and is turned about its own middle")
    }

    // ── agents ──────────────────────────────────────────────────────────────────────────────────────

    private val roaming = lines(
        """{"event":"AgentPositionChanged","simTime":0.0,"agentName":"b1","projectionName":"sky","x":0.0,"y":50.0,"z":0.0}""",
        """{"event":"AgentPositionChanged","simTime":10.0,"agentName":"b1","projectionName":"sky","x":0.0,"y":0.0,"z":0.0}""",
    )

    @Test
    fun anAgentAtRestKeepsItsFacingButNotItsTravelTick() {
        val b = builder(AnimationLayout(), roaming)
        near(-PI / 2, b.placedObjects(5.0).single { it.kind == ObjectKind.AGENT }.heading, "flying up the page")
        val resting = b.placedObjects(20.0).single { it.kind == ObjectKind.AGENT }
        near(-PI / 2, resting.heading, "still facing that way after landing")
        assertTrue(!resting.moving, "but no longer moving")
        fun ticks(t: Double) = b.build(t).commandsOf("agents").filterIsInstance<DrawCmd.Polyline>().size
        assertEquals(1, ticks(5.0), "the travel tick shows while it moves")
        assertEquals(0, ticks(20.0), "and not once it has stopped")
    }
}

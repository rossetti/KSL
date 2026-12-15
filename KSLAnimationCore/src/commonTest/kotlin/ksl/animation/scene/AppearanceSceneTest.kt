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
import ksl.animation.GuidedPathIntersectionDef
import ksl.animation.GuidedPathLinkDef
import ksl.animation.GuidedTransporterDef
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.MovableResourceLayoutElement
import ksl.app.animation.layout.NetworkStationLayoutElement
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.layout.StorageLayoutElement
import ksl.app.animation.layout.StorageStyle
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.layout.ElementAppearance
import ksl.app.animation.layout.LayoutPresentation
import ksl.app.animation.layout.MemberKind
import ksl.app.animation.replay.ReplayModel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A layout's stated height, rotation and asset in the scene: a turned element turns with all its parts, a mover not
 * yet moved faces its stated way, and heights and assets are carried on the placed objects.
 */
class AppearanceSceneTest {

    private fun near(expected: Double, actual: Double?, what: String = "") {
        assertNotNull(actual, "$what: none")
        val off = ((actual - expected) % (2 * PI) + 3 * PI) % (2 * PI) - PI
        assertTrue(abs(off) < 1e-9, "$what: expected $expected, was $actual")
    }

    private fun close(expected: Double, actual: Double, what: String = "") =
        assertTrue(abs(expected - actual) < 1e-9, "$what: expected $expected, was $actual")

    private fun lines(vararg json: String): List<AnimationEvent> = json.map { AnimationEvent.decodeFromLine(it) }

    private fun builder(
        layout: AnimationLayout, events: List<AnimationEvent>, appearance: List<ElementAppearance>,
        options: SceneOptions = SceneOptions(showLegend = false),
    ) = SceneBuilder(
        ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events)), options,
        presentation = LayoutPresentation(appearance = appearance),
    )

    // ── a resource of two units, turned a quarter ───────────────────────────────────────────────────

    private val desk = AnimationLayout(
        objectClasses = listOf(ObjectClassDefinition("Patient", LayoutShape.CIRCLE, "#1f77b4", 10.0)),
        resources = listOf(ResourceLayoutElement("Desk", LayoutPoint(200.0, 100.0), size = 20.0)),
    )

    private val twoBusy = lines(
        """{"event":"EntityCreated","simTime":0.0,"entityId":1,"entityType":"Patient"}""",
        """{"event":"SeizeQueued","simTime":0.0,"entityId":1,"resourceName":"Desk","queueName":"Desk:Q","amountRequested":1}""",
        """{"event":"SeizeAllocated","simTime":0.0,"entityId":1,"resourceName":"Desk","amountAllocated":1}""",
        """{"event":"ResourceStateChanged","simTime":0.0,"resourceName":"Desk","state":"Busy","busyUnits":1,"capacity":2}""",
    )

    @Test
    fun aTurnedResourceLaysItsUnitsOutAlongItsTurn() {
        val plain = builder(desk, twoBusy, emptyList()).placedObjects(1.0).filter { it.kind == ObjectKind.RESOURCE_UNIT }
        assertEquals(listOf(190.0 to 100.0, 210.0 to 100.0), plain.map { it.x to it.y }, "a row across the page unturned")
        assertTrue(plain.all { it.heading == null })

        val b = builder(desk, twoBusy, listOf(ElementAppearance(MemberKind.RESOURCE, "Desk", rotation = 90.0)))
        val turned = b.placedObjects(1.0)
        val units = turned.filter { it.kind == ObjectKind.RESOURCE_UNIT }
        units.zip(listOf(200.0 to 90.0, 200.0 to 110.0)).forEach { (u, at) ->
            close(at.first, u.x, u.id); close(at.second, u.y, u.id)
            near(PI / 2, u.heading, u.id)
        }
        val occupant = turned.single { it.id == "entity/1" }
        close(200.0, occupant.x); close(90.0, occupant.y, "the patient sits in the first unit, where it now is")
        val rects = b.build(1.0).commandsOf("resources").filterIsInstance<DrawCmd.Rect>()
        assertEquals(2, rects.size)
        rects.forEach { near(PI / 2, it.rotation, "each cell is turned with the resource") }
    }

    @Test
    fun aResourceShowsItsHeightAndTheAssetForItsState() {
        val appearance = listOf(
            ElementAppearance(MemberKind.RESOURCE, "Desk", height = 1.1, asset = "desk", busyAsset = "desk-busy"),
            ElementAppearance(MemberKind.OBJECT_CLASS, "Patient", height = 1.7, asset = "person"),
        )
        val objects = builder(desk, twoBusy, appearance).placedObjects(1.0)
        val units = objects.filter { it.kind == ObjectKind.RESOURCE_UNIT }
        assertEquals(listOf("desk-busy", "desk"), units.map { it.asset }, "the busy unit's asset, then the idle one's")
        assertTrue(units.all { it.height == 1.1 })
        val patient = objects.single { it.id == "entity/1" }
        assertEquals(1.7, patient.height)
        assertEquals("person", patient.asset)
        val plain = builder(desk, twoBusy, emptyList()).placedObjects(1.0).filter { it.kind == ObjectKind.RESOURCE_UNIT }
        assertTrue(plain.all { it.height == it.width && it.asset == null }, "unstated, a height follows the size and there is no asset")
    }

    // ── a storage, a station, a background image ────────────────────────────────────────────────────

    @Test
    fun aTurnedStorageTurnsItsBoxAndItsMembersAboutItsMiddle() {
        val layout = AnimationLayout(
            storages = listOf(StorageLayoutElement("Bench", LayoutPoint(100.0, 100.0), style = StorageStyle.LINE, width = 100.0, height = 40.0, spacing = 10.0))
        )
        val events = lines(
            """{"event":"EntityCreated","simTime":0.0,"entityId":1,"entityType":"Part"}""",
            """{"event":"DelayStarted","simTime":0.0,"entityId":1,"duration":10.0,"arrivalTime":10.0,"suspensionName":"Bench"}""",
        )
        val b = builder(layout, events, listOf(ElementAppearance(MemberKind.STORAGE, "Bench", rotation = 90.0, height = 3.0)))
        val objects = b.placedObjects(5.0)
        val box = objects.single { it.kind == ObjectKind.STORAGE }
        near(PI / 2, box.heading)
        assertEquals(3.0, box.height)
        // The first member sits at the box's corner (100, 100); turned a quarter about the middle (150, 120) it is at (170, 70).
        val member = objects.single { it.kind == ObjectKind.STORAGE_MEMBER }
        close(170.0, member.x); close(70.0, member.y)
        val rect = b.build(5.0).commandsOf("storages").filterIsInstance<DrawCmd.Rect>().first()
        near(PI / 2, rect.rotation)
        assertTrue(rect.centered)
        close(150.0, rect.x); close(120.0, rect.y)
    }

    @Test
    fun aTurnedStationStacksWhatIsAtItAlongItsTurn() {
        val layout = AnimationLayout(
            objectClasses = listOf(ObjectClassDefinition("Job", LayoutShape.CIRCLE, "#1f77b4", 10.0)),
            stations = listOf(NetworkStationLayoutElement("Dock", LayoutPoint(300.0, 200.0))),
        )
        val events = lines(
            """{"event":"EnteredNetwork","simTime":0.0,"entityId":1,"networkName":"Net","ingressName":"In","qObjectType":1,"qObjectTypeName":"Job"}""",
            """{"event":"EnteredNetwork","simTime":0.0,"entityId":2,"networkName":"Net","ingressName":"In","qObjectType":1,"qObjectTypeName":"Job"}""",
            """{"event":"StationEntered","simTime":0.0,"entityId":1,"stationName":"Dock"}""",
            """{"event":"StationEntered","simTime":0.0,"entityId":2,"stationName":"Dock"}""",
        )
        val b = builder(
            layout, events, listOf(ElementAppearance(MemberKind.STATION, "Dock", rotation = -90.0, height = 2.0, asset = "dock")),
            SceneOptions(showLegend = false, showStationContents = true),
        )
        val objects = b.placedObjects(1.0)
        val station = objects.single { it.kind == ObjectKind.STATION }
        near(-PI / 2, station.heading)
        assertEquals(2.0, station.height)
        assertEquals("dock", station.asset)
        // Unturned the second job stacks down the page; turned back a quarter, it stacks to the right.
        val second = objects.filter { it.kind == ObjectKind.NETWORK_ENTITY }.maxByOrNull { it.x }!!
        close(309.0, second.x); close(200.0, second.y)
    }

    @Test
    fun aBackgroundImageTurnsAboutItsMiddle() {
        val layout = AnimationLayout(
            background = listOf(
                BackgroundElement(BackgroundKind.IMAGE, listOf(LayoutPoint(0.0, 0.0), LayoutPoint(100.0, 50.0)), imageRef = "floor.png")
            )
        )
        val image = builder(layout, emptyList(), listOf(ElementAppearance(MemberKind.BACKGROUND, "0", rotation = 30.0)))
            .buildStatic().layers.flatMap { it.commands }.filterIsInstance<DrawCmd.Image>().single()
        near(PI / 6, image.rotation)
        assertEquals(0.0 to 0.0, image.x to image.y, "placed as before; the surface turns it about its middle")
    }

    @Test
    fun theWorldTakesInWhatIsTurnedOutOfIt() {
        // A 100 by 50 floor plan turned a quarter about its middle (50, 25) spans y -25 to 75; a storage likewise.
        val layout = AnimationLayout(
            width = 100.0, height = 50.0,
            background = listOf(BackgroundElement(BackgroundKind.IMAGE, listOf(LayoutPoint(0.0, 0.0), LayoutPoint(100.0, 50.0)), imageRef = "floor.png")),
            storages = listOf(StorageLayoutElement("Bench", LayoutPoint(0.0, 0.0), width = 100.0, height = 50.0)),
        )
        val bounds = builder(layout, emptyList(), listOf(
            ElementAppearance(MemberKind.BACKGROUND, "0", rotation = 90.0),
            ElementAppearance(MemberKind.STORAGE, "Bench", rotation = 90.0),
        )).worldBounds()
        assertTrue(bounds.minY <= -25.0 + 1e-9 && bounds.maxY >= 75.0 - 1e-9, "the turned plan is framed whole: $bounds")
    }

    // ── what moves ──────────────────────────────────────────────────────────────────────────────────

    private val yard = AnimationLayout(
        movableResources = listOf(MovableResourceLayoutElement("Forklift", shape = LayoutShape.TRIANGLE, position = LayoutPoint(50.0, 50.0)))
    )

    private val driving = lines(
        """{"event":"SpatialElementMoved","simTime":10.0,"name":"Forklift","fromX":50.0,"fromY":50.0,"toX":50.0,"toY":150.0,"velocity":10.0,"duration":10.0,"arrivalTime":20.0}""",
    )

    @Test
    fun aMoverFacesItsStatedWayUntilItFirstMoves() {
        val b = builder(yard, driving, listOf(ElementAppearance(MemberKind.MOVABLE_RESOURCE, "Forklift", rotation = 180.0, height = 2.2, asset = "forklift")))
        fun mover(t: Double, static: Boolean = false) = b.placedObjects(t, static).single { it.kind == ObjectKind.MOVER }
        near(PI, mover(5.0).heading, "parked, it faces the way the layout says")
        near(PI, mover(0.0, static = true).heading, "and so it is drawn while the layout is edited")
        near(PI / 2, mover(15.0).heading, "on the move, the way it goes")
        near(PI / 2, mover(30.0).heading, "and after, the way it went")
        assertEquals(2.2, mover(5.0).height)
        assertEquals("forklift", mover(5.0).asset)
        assertNull(builder(yard, driving, emptyList()).placedObjects(5.0).single { it.kind == ObjectKind.MOVER }.heading, "unstated, it faces no way")
    }

    @Test
    fun aTransporterCarriesItsHeightAndAsset() {
        val net = AnimationEvent.GuidedPathDefined(
            simTime = 0.0, networkName = "Net", spaceName = "Floor",
            intersections = listOf(GuidedPathIntersectionDef("A", 0.0, 0.0), GuidedPathIntersectionDef("B", 100.0, 0.0)),
            links = listOf(GuidedPathLinkDef("AB", "A", "B", numZones = 2)),
            transporters = listOf(GuidedTransporterDef("Cart", vehicleName = "AGV1")),
        )
        val events = listOf(net, AnimationEvent.GuidedTransporterMoved(0.0, "Cart", "Net", "A", null, 0, spaceName = "Floor"))
        val cart = builder(AnimationLayout(), events, listOf(ElementAppearance(MemberKind.GUIDED_TRANSPORTER, "Cart", height = 1.5, asset = "agv")))
            .placedObjects(1.0).single { it.kind == ObjectKind.TRANSPORTER }
        assertEquals(1.5, cart.height)
        assertEquals("agv", cart.asset)
    }

    @Test
    fun theBrowserReadsTheAppearanceAndTheWorldScale() {
        val json = """{"width":100.0,"appearance":[{"kind":"RESOURCE","name":"Desk","rotation":90.0,"busyAsset":"desk-busy"}],"worldScale":0.01}"""
        val p = LayoutPresentation.fromLayoutJson(json)
        assertEquals(listOf(ElementAppearance(MemberKind.RESOURCE, "Desk", rotation = 90.0, busyAsset = "desk-busy")), p.appearance)
        assertEquals(0.01, p.worldScale)
        assertTrue(!p.isEmpty)
    }
}

package ksl.app.animation.scene

import ksl.animation.AnimationEvent
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.animation.GuidedPathIntersectionDef
import ksl.animation.GuidedPathLinkDef
import ksl.animation.GuidedTransporterDef
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LayoutShape
import ksl.app.animation.layout.LocationLayoutElement
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.ReplayModel
import ksl.app.animation.style.RgbaColor
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The things in the world at a moment of the replay, before they are drawn: what each is, where, how large,
 * and in what state, with an id that stays the same from frame to frame.
 */
class PlacedObjectsTest {

    private fun builder(layout: AnimationLayout?, events: List<AnimationEvent>): SceneBuilder =
        SceneBuilder(ReplayModel.build(AnimationSource(layout, AnimationTraceHeader(), events)))

    private fun lines(vararg json: String): List<AnimationEvent> = json.map { AnimationEvent.decodeFromLine(it) }

    private fun near(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 1e-9, "expected $expected, was $actual")

    // ── a one-nurse clinic ──────────────────────────────────────────────────────────────────────────

    private val clinic = AnimationLayout(
        objectClasses = listOf(
            ObjectClassDefinition("Patient", LayoutShape.CIRCLE, "#1f77b4", 10.0),
            ObjectClassDefinition("VipPatient", LayoutShape.TRIANGLE, "#d62728", 12.0),
        ),
        queues = listOf(QueueLayoutElement("Nurse:Q", LayoutPoint(300.0, 200.0), growthDegrees = 90.0, spacing = 12.0, maxShown = 10)),
        resources = listOf(ResourceLayoutElement("Nurse", LayoutPoint(420.0, 200.0), size = 20.0)),
    )

    /** Patient 1 is with the nurse, 2 and 3 wait, and 4 walks from (100, 100) to (200, 100) over ten minutes. */
    private val clinicEvents = lines(
        """{"event":"EntityCreated","simTime":1.0,"entityId":1,"entityType":"Patient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":2,"entityType":"Patient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":3,"entityType":"VipPatient"}""",
        """{"event":"EntityCreated","simTime":1.0,"entityId":4,"entityType":"Patient"}""",
        """{"event":"SeizeQueued","simTime":1.0,"entityId":1,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"SeizeAllocated","simTime":1.0,"entityId":1,"resourceName":"Nurse","amountAllocated":1}""",
        """{"event":"ResourceStateChanged","simTime":1.0,"resourceName":"Nurse","state":"Busy","busyUnits":1,"capacity":1}""",
        """{"event":"SeizeQueued","simTime":2.0,"entityId":2,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"SeizeQueued","simTime":3.0,"entityId":3,"resourceName":"Nurse","queueName":"Nurse:Q","amountRequested":1}""",
        """{"event":"MoveStarted","simTime":1.0,"entityId":4,"fromX":100.0,"fromY":100.0,"toX":200.0,"toY":100.0,"velocity":10.0,"duration":10.0,"arrivalTime":11.0,"fromZ":0.0,"toZ":0.0,"fromLocationName":null,"toLocationName":null}""",
    )

    @Test
    fun theClinicPlacesEachPatientOnceWhereItIsAndTheNurseInHerState() {
        val objects = builder(clinic, clinicEvents).placedObjects(5.0)
        assertEquals(objects.size, objects.map { it.id }.toSet().size, "ids are unique")
        assertEquals(
            listOf(
                "entity/2" to ObjectKind.QUEUE_MEMBER, "entity/3" to ObjectKind.QUEUE_MEMBER,
                "resource/Nurse/0" to ObjectKind.RESOURCE_UNIT, "entity/1" to ObjectKind.OCCUPANT,
                "entity/4" to ObjectKind.ENTITY,
            ),
            objects.map { it.id to it.kind },
            "in drawing order: the line, the nurse and her patient, then the patient walking"
        )
        val byId = objects.associateBy { it.id }

        val nurse = byId.getValue("resource/Nurse/0")
        assertEquals(listOf(420.0, 200.0, 20.0), listOf(nurse.x, nurse.y, nurse.width))
        assertEquals(ObjectState.BUSY, nurse.state)
        assertEquals("resource/Nurse/0", byId.getValue("entity/1").parent, "the patient in service is in the nurse's unit")

        val second = byId.getValue("entity/3")
        assertEquals(listOf(300.0, "queue/Nurse:Q"), listOf(second.x, second.parent))
        near(212.0, second.y)
        assertEquals(LayoutShape.TRIANGLE, second.shape, "a member is drawn as its own type")
        assertEquals(RgbaColor.parse("#d62728"), second.color)

        val walking = byId.getValue("entity/4")
        assertEquals(listOf(140.0, 100.0, 0.0), listOf(walking.x, walking.y, walking.z), "four tenths of the way at t = 5")
        assertEquals(0.0, walking.heading, "walking east")
        assertTrue(walking.moving)
    }

    @Test
    fun atRestTheClinicHasOnlyItsNurseWithNoState() {
        val objects = builder(clinic, clinicEvents).placedObjects(5.0, static = true)
        assertEquals(listOf("resource/Nurse/0"), objects.map { it.id })
        assertNull(objects.single().state)
    }

    // ── a conveyor ──────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aConveyorPlacesEveryCellAlongItsBeltAndKnowsWhichAreTaken() {
        val layout = AnimationLayout(
            locations = listOf(LocationLayoutElement("In", LayoutPoint(0.0, 0.0)), LocationLayoutElement("Out", LayoutPoint(40.0, 0.0)))
        )
        val events = listOf(
            AnimationEvent.ConveyorDefined(0.0, "Belt", listOf("In", "Out"), listOf(0, 4)),
            AnimationEvent.ConveyorItemMoved(1.0, 9, "Belt", 1),
            AnimationEvent.ConveyorItemMoved(2.0, 9, "Belt", 2),
        )
        val cells = builder(layout, events).placedObjects(2.5).filter { it.kind == ObjectKind.CONVEYOR_CELL }
        assertEquals((0..4).map { "conveyor/Belt/$it" }, cells.map { it.id })
        assertEquals(listOf(0.0, 10.0, 20.0, 30.0, 40.0), cells.map { it.x }, "evenly along the belt from In to Out")
        assertEquals(
            listOf(ObjectState.EMPTY, ObjectState.EMPTY, ObjectState.OCCUPIED, ObjectState.EMPTY, ObjectState.EMPTY),
            cells.map { it.state },
            "the item has moved on from cell 1 to cell 2"
        )
        assertTrue(cells.all { it.height == 0.0 && it.parent == "conveyor/Belt" }, "cells lie flat on the floor")
    }

    // ── a guided cart and its loads ─────────────────────────────────────────────────────────────────

    private val network = AnimationEvent.GuidedPathDefined(
        simTime = 0.0, networkName = "Net", spaceName = "Floor",
        intersections = listOf(GuidedPathIntersectionDef("A", 0.0, 0.0), GuidedPathIntersectionDef("B", 100.0, 0.0)),
        links = listOf(GuidedPathLinkDef("AB", "A", "B", numZones = 4, bidirectional = true)),
        transporters = listOf(GuidedTransporterDef("Cart", vehicleName = "AGV1"))
    )

    private val cartEvents = listOf(
        network,
        AnimationEvent.GuidedTransporterMoved(0.0, "Cart", "Net", "A", null, 0, spaceName = "Floor"),
        AnimationEvent.GuidedTransporterStateChanged(0.0, "Cart", "Net", "MOVING_EMPTY", spaceName = "Floor"),
        AnimationEvent.GuidedTransporterMoved(10.0, "Cart", "Net", "AB.Zone1", "AB", 1, spaceName = "Floor"),
        AnimationEvent.EntityCreated(1.0, 7, "Part"),
        AnimationEvent.EntityCreated(1.0, 8, "Part"),
        AnimationEvent.VehicleLoadBoarded(2.0, 7, "AGV1", bodyName = "Cart"),
        AnimationEvent.VehicleLoadBoarded(3.0, 8, "AGV1", bodyName = "Cart"),
    )

    @Test
    fun aCartCarriesItsLoadsAsOneObjectThatCountsThem() {
        val objects = builder(AnimationLayout(), cartEvents).placedObjects(5.0)
        assertEquals(listOf("transporter/Cart", "entity/7"), objects.map { it.id }, "the parts are not drawn again elsewhere")
        val (cart, load) = objects
        assertEquals(ObjectKind.TRANSPORTER, cart.kind)
        assertEquals(ObjectState.LOADED, cart.state, "loaded once a part is aboard, whatever the cart reports")
        assertTrue(cart.marks.isEmpty())
        assertEquals(ObjectKind.LOAD, load.kind)
        assertEquals(listOf(2, "transporter/Cart"), listOf(load.count, load.parent))
        assertEquals(listOf(cart.x, cart.y), listOf(load.x, load.y), "seated on the cart")
        near(cart.width * 0.5, load.width)
    }

    @Test
    fun aBlockedCartIsMarkedUnlessItsColourSaysSo() {
        val blocked = cartEvents + AnimationEvent.GuidedTransporterStateChanged(4.0, "Cart", "Net", "BLOCKED", spaceName = "Floor")
        val cart = builder(AnimationLayout(), blocked).placedObjects(5.0).first()
        assertEquals(ObjectState.BLOCKED, cart.state, "blocked outranks loaded")
        assertEquals(listOf(ObjectState.BLOCKED), cart.marks.map { it.state })
    }

    // ── keys and drawing order ──────────────────────────────────────────────────────────────────────

    @Test
    fun anEntityHoldingOneResourceWhileWaitingForAnotherIsPlacedInBothKeyedByWhereItIs() {
        val layout = clinic.copy(
            queues = clinic.queues + QueueLayoutElement("Doctor:Q", LayoutPoint(300.0, 300.0)),
            resources = clinic.resources + ResourceLayoutElement("Doctor", LayoutPoint(420.0, 300.0)),
        )
        val events = clinicEvents + lines(
            """{"event":"SeizeQueued","simTime":4.0,"entityId":1,"resourceName":"Doctor","queueName":"Doctor:Q","amountRequested":1}""",
        )
        val one = builder(layout, events).placedObjects(5.0).filter { it.id == "entity/1" }
        assertEquals(listOf("queue/Doctor:Q", "resource/Nurse/0"), one.map { it.parent }.sortedBy { it })
        val all = builder(layout, events).placedObjects(5.0)
        assertEquals(all.size, all.map { it.id to it.parent }.toSet().size, "the id with its parent is unique")
    }

    @Test
    fun aMoversStateMarkIsDrawnOverWhatItCarries() {
        val mover = PlacedObject(
            "mover/M", ObjectKind.MOVER, 0.0, 0.0, width = 10.0, color = RgbaColor.BLACK,
            marks = listOf(StateMark(ObjectState.CARRYING, RgbaColor.RED), StateMark(ObjectState.OUT_OF_SERVICE, RgbaColor.DARK_GRAY))
        )
        val carried = PlacedObject("entity/5", ObjectKind.OCCUPANT, 0.0, 0.0, width = 5.5, color = RgbaColor.WHITE, parent = "mover/M")
        val cmds = PlanProjector(SceneOptions()).project(listOf(WorldItem.Placed(mover), WorldItem.Placed(carried)))
        assertEquals(
            listOf("glyph BLACK", "ring RED", "glyph WHITE", "ring DARK_GRAY"),
            cmds.map {
                when (it) {
                    is DrawCmd.Glyph -> "glyph " + if (it.fill == RgbaColor.BLACK) "BLACK" else "WHITE"
                    is DrawCmd.Circle -> "ring " + if (it.stroke == RgbaColor.RED) "RED" else "DARK_GRAY"
                    else -> it.toString()
                }
            }
        )
    }
}

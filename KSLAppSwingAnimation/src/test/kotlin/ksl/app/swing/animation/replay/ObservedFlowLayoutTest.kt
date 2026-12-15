package ksl.app.swing.animation.replay

import ksl.animation.AnimationEvent
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.animation.ElementKind
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LocationLayoutElement
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.io.AnimationSource
import ksl.app.animation.replay.EntityRoutes
import ksl.app.animation.replay.LocationFlow
import ksl.app.animation.replay.ResourceLocations
import ksl.app.animation.replay.withReadableOrientation
import ksl.app.animation.replay.withResourcesAtTheirLocations
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.math.hypot
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Covers what a generated layout now takes from the trace beyond positions: which way round the process runs,
 * which places connect to which, and where each machine stands.
 *
 * None of this is in a model's structure. A `DistancesModel` says how far apart its locations are and nothing
 * about which end is the entrance; nothing anywhere says the resource `Press` lives at the location `PressBay`.
 * The trace has all of it, and these are the assertions that say it is being read correctly — a layout that
 * silently stopped recovering any of them would still render, just wrongly.
 */
class ObservedFlowLayoutTest {

    private fun move(entity: Long, from: String, to: String, t: Double) = AnimationEvent.MoveStarted(
        simTime = t, entityId = entity, fromX = Double.NaN, fromY = Double.NaN,
        toX = Double.NaN, toY = Double.NaN, velocity = 1.0, duration = 1.0, arrivalTime = t + 1.0,
        fromLocationName = from, toLocationName = to
    )

    /** One part: created at Intake, seizes there, then walks Intake -> Middle -> Outgoing. */
    private val flowEvents = listOf(
        AnimationEvent.EntityCreated(0.0, 1L, "Part"),
        AnimationEvent.SeizeQueued(0.5, 1L, "Sorter", "Sorter:Q", 1),
        move(1L, "Intake", "Middle", 1.0),
        AnimationEvent.SeizeQueued(2.5, 1L, "Press", "Press:Q", 1),
        move(1L, "Middle", "Outgoing", 3.0),
    )

    @Test
    @DisplayName("the reading order of a venue is recovered from how entities moved through it")
    fun locationFlowRanksInProcessOrder() {
        val ranks = LocationFlow().also { acc -> flowEvents.forEach(acc::accept) }.result()
        val order = ranks.entries.sortedWith(compareBy({ it.value }, { it.key })).map { it.key }
        assertEquals(listOf("Intake", "Middle", "Outgoing"), order)
    }

    @Test
    @DisplayName("routes are the pairs entities travelled, undirected and without duplicates")
    fun entityRoutesAreTheObservedPairs() {
        val routes = EntityRoutes().also { acc ->
            (flowEvents + move(2L, "Outgoing", "Middle", 9.0)).forEach(acc::accept)
        }.result()
        // Outgoing->Middle is the same corridor as Middle->Outgoing; drawing it twice only doubles the line.
        assertEquals(listOf("Intake" to "Middle", "Middle" to "Outgoing"), routes)
    }

    /**
     * The first machine in a flow is the hard case: an entity is created at the first place and seizes there
     * before it has moved anywhere, so at seize time the trace has not yet said where it is. Left unhandled,
     * every model's first station is the one stranded off the floor plan.
     */
    @Test
    @DisplayName("a resource is placed at the location its work happens at, including the first one")
    fun resourceLocationsIncludeTheFirstStation() {
        val at = ResourceLocations().also { acc -> flowEvents.forEach(acc::accept) }.result()
        assertEquals("Intake", at["Sorter"], "the first station, never reached by a move")
        assertEquals("Middle", at["Press"])
    }

    // ── orientation ─────────────────────────────────────────────────────────────────────────────────

    /** Three locations on a line running the wrong way: the process starts at the right. */
    private fun backwards() = AnimationLayout(
        width = 400.0, height = 400.0,
        locations = listOf(
            LocationLayoutElement("Intake", LayoutPoint(300.0, 100.0)),
            LocationLayoutElement("Middle", LayoutPoint(200.0, 100.0)),
            LocationLayoutElement("Outgoing", LayoutPoint(100.0, 100.0)),
        ),
        resources = listOf(ResourceLayoutElement("Sorter", LayoutPoint(300.0, 100.0))),
        queues = listOf(QueueLayoutElement("Sorter:Q", LayoutPoint(300.0, 100.0))),
    )

    private fun spacings(layout: AnimationLayout): Map<Pair<String, String>, Double> {
        val placed = layout.locations.mapNotNull { l -> l.position?.let { l.locationName to it } }.sortedBy { it.first }
        val out = HashMap<Pair<String, String>, Double>()
        for (i in placed.indices) for (j in i + 1 until placed.size) {
            val (an, a) = placed[i]; val (bn, b) = placed[j]
            out[an to bn] = hypot(a.x - b.x, a.y - b.y)
        }
        return out
    }

    @Test
    @DisplayName("a backwards placement is turned to read left to right")
    fun orientationPutsTheProcessInReadingOrder() {
        val turned = backwards().withReadableOrientation(listOf("Intake", "Middle", "Outgoing"))
        val x = turned.locations.associate { it.locationName to assertNotNull(it.position).x }
        assertTrue(x.getValue("Intake") < x.getValue("Middle"), "the process must start on the left: $x")
        assertTrue(x.getValue("Middle") < x.getValue("Outgoing"))
    }

    /**
     * The whole justification for turning a placement automatically is that it costs nothing: a rigid transform
     * preserves every distance, so a placement derived from a distance matrix stays faithful. A sign error would
     * still produce a plausible-looking picture, with the wrong distances in it.
     */
    @Test
    @DisplayName("turning a placement preserves every distance in it")
    fun orientationIsRigid() {
        val before = backwards()
        val after = before.withReadableOrientation(listOf("Intake", "Middle", "Outgoing"))
        val b = spacings(before)
        val a = spacings(after)
        assertTrue(b.isNotEmpty())
        for ((pair, distance) in b) assertEquals(distance, assertNotNull(a[pair]), 1e-9, "$pair moved")
    }

    @Test
    @DisplayName("what sits on a location travels with it")
    fun coLocatedElementsFollowTheirLocation() {
        val turned = backwards().withReadableOrientation(listOf("Intake", "Middle", "Outgoing"))
        val intake = assertNotNull(turned.locations.first { it.locationName == "Intake" }.position)
        assertEquals(intake.x, turned.resources.single().position.x, 1e-9, "the machine stayed on its location")
        assertEquals(intake.y, turned.resources.single().position.y, 1e-9)
        assertEquals(intake.x, turned.queues.single().position.x, 1e-9)
    }

    /**
     * Refusing is a real outcome, not a gap. When the first and last of the process are not on the outside of
     * the placement there is no rotation that reads correctly, and a partially-correct turn would be harder to
     * explain than leaving it alone.
     */
    @Test
    @DisplayName("a placement that cannot be made to read left to right is left alone")
    fun orientationDeclinesWhenNoOrientationWorks() {
        // Middle is the far corner of a triangle, so it is leftmost or rightmost in every orientation that
        // puts Intake and Outgoing on the outside.
        val awkward = AnimationLayout(
            locations = listOf(
                LocationLayoutElement("Intake", LayoutPoint(0.0, 0.0)),
                LocationLayoutElement("Outgoing", LayoutPoint(10.0, 0.0)),
                LocationLayoutElement("Middle", LayoutPoint(5.0, 60.0)),
            )
        )
        val turned = awkward.withReadableOrientation(listOf("Intake", "Middle", "Outgoing"))
        assertEquals(awkward, turned, "no valid orientation exists, so the layout passes through untouched")
    }

    @Test
    @DisplayName("a layout with nothing placed passes through")
    fun orientationIsANoOpWithoutPlacedLocations() {
        val empty = AnimationLayout(width = 100.0, height = 100.0)
        assertEquals(empty, empty.withReadableOrientation(listOf("Intake", "Outgoing")))
    }
}

/**
 * Covers the assembly step: machines onto the places their work happens, and the consequences that follow.
 *
 * Driven through the real generator rather than the overlay in isolation, because what matters is that a
 * generated layout comes out this way — the overlay being correct while nothing calls it would look identical
 * to a passing test.
 */
class StationAssemblyTest {

    private fun move(entity: Long, from: String, to: String, t: Double) = AnimationEvent.MoveStarted(
        simTime = t, entityId = entity, fromX = Double.NaN, fromY = Double.NaN,
        toX = Double.NaN, toY = Double.NaN, velocity = 1.0, duration = 1.0, arrivalTime = t + 1.0,
        fromLocationName = from, toLocationName = to
    )

    private val events = listOf(
        AnimationEvent.EntityCreated(0.0, 1L, "Part"),
        AnimationEvent.ResourceStateChanged(0.1, "Press", "Busy", busyUnits = 1, capacity = 3),
        AnimationEvent.SeizeQueued(0.5, 1L, "Sorter", "Sorter:Q", 1),
        move(1L, "Intake", "PressBay", 1.0),
        AnimationEvent.SeizeQueued(2.5, 1L, "Press", "Press:Q", 1),
        AnimationEvent.QueueLengthChanged(2.5, "Press:Q", 4),
    )

    private val layout = AnimationLayout(
        width = 800.0, height = 400.0,
        locations = listOf(
            LocationLayoutElement("Intake", LayoutPoint(100.0, 200.0)),
            LocationLayoutElement("PressBay", LayoutPoint(500.0, 200.0)),
        ),
        // Where a scaffold puts them: a column off to one side, unrelated to the venue.
        resources = listOf(
            ResourceLayoutElement("Sorter", LayoutPoint(20.0, 20.0), size = 10.0),
            ResourceLayoutElement("Press", LayoutPoint(20.0, 90.0), size = 10.0),
        ),
        queues = listOf(
            QueueLayoutElement("Sorter:Q", LayoutPoint(0.0, 20.0)),
            QueueLayoutElement("Press:Q", LayoutPoint(0.0, 90.0)),
        ),
    )

    private fun assembled(): AnimationLayout = layout.withResourcesAtTheirLocations(
        AnimationSource(layout = null, header = AnimationTraceHeader(), events = events)
    )

    @Test
    @DisplayName("a machine is placed at the location its work happens at, and lifted clear of it")
    fun machinesLandOnTheirLocations() {
        val out = assembled()
        val press = out.resources.first { it.resourceName == "Press" }
        assertEquals(500.0, press.position.x, 1e-9, "the machine is over PressBay")
        // Lifted, because a mover at rest stands ON the location and would otherwise cover the machine.
        assertTrue(press.position.y < 200.0, "the machine must clear the spot a worker stands on")
    }

    @Test
    @DisplayName("a multi-server machine's queue head clears its whole block")
    fun queueHeadClearsACapacityWideBlock() {
        val out = assembled()
        val press = out.resources.first { it.resourceName == "Press" }
        val queue = out.queues.first { it.queueName == "Press:Q" }
        // Three cells of `size`, centred: the block's left edge is 1.5 sizes out, not half a size.
        val leftEdge = press.position.x - 3 * press.size / 2
        assertTrue(
            queue.position.x <= leftEdge,
            "head at ${queue.position.x} is inside a block reaching to $leftEdge",
        )
        assertEquals(180.0, queue.growthDegrees, "members grow away to the left, so a row reads queue -> server")
    }

    @Test
    @DisplayName("machines whose work happens at the same place are stacked, not drawn over one another")
    fun machinesSharingAPlaceAreStacked() {
        // Two recruiters at one booth: the work for both happens at Booth.
        val shared = listOf(
            AnimationEvent.EntityCreated(0.0, 1L, "Visitor"),
            AnimationEvent.EntityCreated(0.0, 2L, "Visitor"),
            move(1L, "Door", "Booth", 1.0),
            move(2L, "Door", "Booth", 1.0),
            AnimationEvent.SeizeQueued(2.5, 1L, "Left", "Left:Q", 1),
            AnimationEvent.SeizeQueued(2.5, 2L, "Right", "Right:Q", 1),
        )
        val venue = AnimationLayout(
            width = 800.0, height = 400.0,
            locations = listOf(
                LocationLayoutElement("Door", LayoutPoint(100.0, 200.0)),
                LocationLayoutElement("Booth", LayoutPoint(500.0, 200.0)),
            ),
            resources = listOf(
                ResourceLayoutElement("Left", LayoutPoint(20.0, 20.0), size = 10.0),
                ResourceLayoutElement("Right", LayoutPoint(20.0, 90.0), size = 10.0),
            ),
            queues = listOf(
                QueueLayoutElement("Left:Q", LayoutPoint(0.0, 20.0)),
                QueueLayoutElement("Right:Q", LayoutPoint(0.0, 90.0)),
            ),
        )
        val out = venue.withResourcesAtTheirLocations(AnimationSource(null, AnimationTraceHeader(), shared))
        val left = out.resources.first { it.resourceName == "Left" }
        val right = out.resources.first { it.resourceName == "Right" }
        assertEquals(500.0, left.position.x, 1e-9, "both machines stand over Booth")
        assertEquals(500.0, right.position.x, 1e-9, "both machines stand over Booth")
        assertTrue(
            kotlin.math.abs(left.position.y - right.position.y) >= left.size,
            "the two blocks must not overlap: they are at y ${left.position.y} and ${right.position.y}"
        )
        assertTrue(left.position.y < 200.0 && right.position.y < 200.0, "both clear the spot a worker stands on")
        for ((res, q) in listOf(left to "Left:Q", right to "Right:Q")) {
            val queue = out.queues.first { it.queueName == q }
            assertEquals(res.position.y, queue.position.y, 1e-9, "$q stays in its machine's row")
        }
    }

    // A ward served by a robot: a patient's sample rides the cart from Lab to Ward3, waits in a hold there, and
    // the ward's nurse is seized there. Only the cart carries anything, so no MoveStarted is ever seen.
    private fun wardEvents() = listOf(
        AnimationEvent.EntityCreated(0.0, 1L, "Sample"),
        AnimationEvent.VehicleLoadBoarded(1.0, 1L, "Robot", bodyName = "Robot", locationName = "Lab"),
        AnimationEvent.QObjectEnqueued(1.5, 1L, "Robot:RequestQ"),
        AnimationEvent.VehicleLoadAlighted(4.0, 1L, "Robot", bodyName = "Robot", locationName = "Ward3"),
        AnimationEvent.QObjectEnqueued(4.0, 1L, "SampleHold"),
        AnimationEvent.QObjectEnqueued(4.5, 1L, "Nurse3:Q"),
        AnimationEvent.SeizeQueued(4.5, 1L, "Nurse3", "Nurse3:Q", 1),
    )

    private fun ward(vararg extraQueues: QueueLayoutElement) = AnimationLayout(
        width = 800.0, height = 400.0,
        locations = listOf(
            LocationLayoutElement("Lab", LayoutPoint(100.0, 200.0)),
            LocationLayoutElement("Ward3", LayoutPoint(500.0, 200.0)),
        ),
        resources = listOf(ResourceLayoutElement("Nurse3", LayoutPoint(20.0, 20.0), size = 10.0)),
        queues = listOf(
            QueueLayoutElement("Nurse3:Q", LayoutPoint(0.0, 20.0)),
            QueueLayoutElement("SampleHold", LayoutPoint(0.0, 60.0)),
            QueueLayoutElement("Robot:RequestQ", LayoutPoint(0.0, 100.0)),
        ) + extraQueues,
    )

    @Test
    @DisplayName("a load set down by a vehicle puts the machine it seizes at the place it was set down")
    fun vehicleLoadsPlaceTheirMachines() {
        val out = ward().withResourcesAtTheirLocations(AnimationSource(null, AnimationTraceHeader(), wardEvents()))
        val nurse = out.resources.first { it.resourceName == "Nurse3" }
        assertEquals(500.0, nurse.position.x, 1e-9, "the nurse stands over Ward3, where the cart set the sample down")
        val queue = out.queues.first { it.queueName == "Nurse3:Q" }
        assertEquals(nurse.position.y, queue.position.y, 1e-9, "the nurse's queue stays beside the nurse")
    }

    @Test
    @DisplayName("a queue with no machine on the floor goes where its members joined it")
    fun unownedQueuesGoWhereTheyWereJoined() {
        val out = ward().withResourcesAtTheirLocations(AnimationSource(null, AnimationTraceHeader(), wardEvents()))
        val hold = out.queues.first { it.queueName == "SampleHold" }
        val request = out.queues.first { it.queueName == "Robot:RequestQ" }
        // The hold was joined at Ward3, the cart's request queue at Lab, where the sample was picked up.
        assertTrue(hypot(hold.position.x - 500.0, hold.position.y - 200.0) < 40.0, "the hold is at Ward3: ${hold.position}")
        assertTrue(hypot(request.position.x - 100.0, request.position.y - 200.0) < 40.0, "the request queue is at Lab: ${request.position}")
        assertTrue(hold.position.y > 200.0, "below its place, clear of the machine above it")
        assertEquals(180.0, hold.growthDegrees, "members grow away to the left, as a station's queue does")
        val nurse = out.resources.first { it.resourceName == "Nurse3" }
        assertTrue(
            kotlin.math.abs(hold.position.y - nurse.position.y) >= nurse.size,
            "the hold is not drawn in the nurse's row: ${hold.position.y} and ${nurse.position.y}"
        )
    }

    @Test
    @DisplayName("a queue never joined in the run goes to the place it is named for, or stays where it was")
    fun unjoinedQueuesGoByName() {
        val out = ward(
            QueueLayoutElement("Lab:Overflow", LayoutPoint(0.0, 140.0)),
            QueueLayoutElement("Spare", LayoutPoint(0.0, 180.0)),
        ).withResourcesAtTheirLocations(AnimationSource(null, AnimationTraceHeader(), wardEvents()))
        val overflow = out.queues.first { it.queueName == "Lab:Overflow" }
        assertTrue(kotlin.math.abs(overflow.position.x - 100.0) < 20.0 && overflow.position.y > 200.0, "named for Lab, below it: ${overflow.position}")
        val spare = out.queues.first { it.queueName == "Spare" }
        assertEquals(LayoutPoint(0.0, 180.0), spare.position, "nothing places it, so it is left alone")
    }

    @Test
    @DisplayName("queues that share a place are drawn in rows of their own")
    fun queuesSharingAPlaceAreStacked() {
        val out = ward(QueueLayoutElement("Lab:Overflow", LayoutPoint(0.0, 140.0)))
            .withResourcesAtTheirLocations(AnimationSource(null, AnimationTraceHeader(), wardEvents()))
        val a = out.queues.first { it.queueName == "Robot:RequestQ" }
        val b = out.queues.first { it.queueName == "Lab:Overflow" }
        assertTrue(kotlin.math.abs(a.position.y - b.position.y) >= 10.0, "two queues at Lab: y ${a.position.y} and ${b.position.y}")
    }

    @Test
    @DisplayName("the labels that only repeat their neighbours are hidden")
    fun redundantLabelsAreSuppressed() {
        val out = assembled()
        fun hidden(kind: ElementKind, name: String) =
            out.labels.any { it.kind == kind && it.name == name && !it.visible }
        assertTrue(hidden(ElementKind.LOCATION, "PressBay"), "the location name repeats the machine's")
        assertTrue(hidden(ElementKind.QUEUE, "Press:Q"), "the queue's name repeats it again")
        assertTrue(
            out.labels.any { it.kind == ElementKind.QUEUE && it.name == "Press:Q" && it.valueVisible },
            "but the queue's count is the part that carries information",
        )
    }
}

package ksl.app.animation.diagnostics

import ksl.app.animation.layout.AnchorRef
import ksl.animation.AnimationEvent
import ksl.app.animation.layout.AnimationLayout
import ksl.animation.AnimationTraceHeader
import ksl.app.animation.layout.BarDisplayElement
import ksl.animation.ElementKind
import ksl.app.animation.layout.ElementLabel
import ksl.app.animation.layout.GuidedTransporterLayoutElement
import ksl.app.animation.layout.LayoutPoint
import ksl.app.animation.layout.LocationLayoutElement
import ksl.app.animation.layout.MovableResourceLayoutElement
import ksl.app.animation.layout.ObjectClassDefinition
import ksl.app.animation.layout.PathDefinition
import ksl.app.animation.layout.QueueLayoutElement
import ksl.app.animation.layout.ResourceLayoutElement
import ksl.app.animation.io.AnimationSource
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Each check against a layout that has the defect it looks for and one that does not, and Tidy's promise: it
 * makes the fixes that leave a layout better and none that leave it with a defect it did not have.
 */
class LayoutDiagnosticsTest {

    // ── a small run: one part through two machines ─────────────────────────────────────────────────────

    private fun run(vararg extra: AnimationEvent): List<AnimationEvent> = listOf(
        AnimationEvent.EntityCreated(0.0, 1L, "Part"),
        AnimationEvent.ResourceStateChanged(0.0, "Cutter", "Idle", busyUnits = 0, capacity = 1),
        AnimationEvent.ResourceStateChanged(0.0, "Polisher", "Idle", busyUnits = 0, capacity = 1),
        AnimationEvent.SeizeQueued(1.0, 1L, "Cutter", "Cutter:Q", 1),
        AnimationEvent.QueueLengthChanged(1.0, "Cutter:Q", 1),
        AnimationEvent.QueueLengthChanged(1.5, "Cutter:Q", 0),
        AnimationEvent.SeizeAllocated(1.5, 1L, "Cutter", 1),
        AnimationEvent.ResourceStateChanged(1.5, "Cutter", "Busy", busyUnits = 1, capacity = 1),
        AnimationEvent.ResourceStateChanged(4.0, "Cutter", "Idle", busyUnits = 0, capacity = 1),
        AnimationEvent.SeizeQueued(5.0, 1L, "Polisher", "Polisher:Q", 1),
        AnimationEvent.QueueLengthChanged(5.0, "Polisher:Q", 1),
        AnimationEvent.QueueLengthChanged(5.5, "Polisher:Q", 0),
        AnimationEvent.SeizeAllocated(5.5, 1L, "Polisher", 1),
        AnimationEvent.ResourceStateChanged(5.5, "Polisher", "Busy", busyUnits = 1, capacity = 1),
        AnimationEvent.ResourceStateChanged(9.0, "Polisher", "Idle", busyUnits = 0, capacity = 1),
        *extra,
        AnimationEvent.EntityDisposed(10.0, 1L),
    )

    /** Two machines in a row, the work going left to right, each queue growing left from just before it. */
    private val clean = AnimationLayout(
        width = 800.0, height = 400.0,
        resources = listOf(
            ResourceLayoutElement("Cutter", LayoutPoint(250.0, 200.0), size = 40.0),
            ResourceLayoutElement("Polisher", LayoutPoint(550.0, 200.0), size = 40.0),
        ),
        queues = listOf(
            QueueLayoutElement("Cutter:Q", LayoutPoint(205.0, 200.0), growthDegrees = 180.0, spacing = 12.0, maxShown = 3),
            QueueLayoutElement("Polisher:Q", LayoutPoint(505.0, 200.0), growthDegrees = 180.0, spacing = 12.0, maxShown = 3),
        ),
        labels = listOf(
            ElementLabel(ElementKind.QUEUE, "Cutter:Q", visible = false),
            ElementLabel(ElementKind.QUEUE, "Polisher:Q", visible = false),
        ),
    )

    private fun findings(layout: AnimationLayout, events: List<AnimationEvent> = run()): List<LayoutFinding> =
        LayoutDiagnostics.check(AnimationSource(layout, AnimationTraceHeader(), events))

    private fun of(check: LayoutCheck, layout: AnimationLayout, events: List<AnimationEvent> = run()) =
        findings(layout, events).filter { it.check == check }

    private fun AnimationLayout.resourceAt(name: String, x: Double, y: Double) =
        copy(resources = resources.map { if (it.resourceName == name) it.copy(position = LayoutPoint(x, y)) else it })

    private fun AnimationLayout.queue(name: String, change: (QueueLayoutElement) -> QueueLayoutElement) =
        copy(queues = queues.map { if (it.queueName == name) change(it) else it })

    @Test
    @DisplayName("the clean layout passes every check")
    fun theCleanLayoutPasses() {
        assertEquals(emptyList(), findings(clean).map { "${it.check.id}: ${it.message}" })
    }

    @Test
    @DisplayName("flow-direction: the first machine drawn right of the last")
    fun flowDirection() {
        val backwards = clean.resourceAt("Cutter", 650.0, 200.0).queue("Cutter:Q") { it.copy(position = LayoutPoint(605.0, 200.0)) }
            .resourceAt("Polisher", 250.0, 200.0).queue("Polisher:Q") { it.copy(position = LayoutPoint(205.0, 200.0)) }
        val found = of(LayoutCheck.FLOW_DIRECTION, backwards).single()
        assertEquals("Cutter", found.name)
        assertEquals(null, found.fix, "no rigid change can be worked out for a hand-placed layout")
        assertTrue(of(LayoutCheck.FLOW_DIRECTION, clean).isEmpty())
    }

    @Test
    @DisplayName("queue-direction: a queue growing into its own machine, fixed by turning it away")
    fun queueDirection() {
        val inward = clean.queue("Cutter:Q") { it.copy(growthDegrees = 0.0) }
        val found = of(LayoutCheck.QUEUE_DIRECTION, inward).single()
        assertEquals("Cutter:Q", found.name)
        assertEquals(180.0, (found.fix as LayoutFix.Queue).growthDegrees)
        assertTrue(of(LayoutCheck.QUEUE_DIRECTION, found.fix!!.applyTo(inward)).isEmpty())
        assertTrue(of(LayoutCheck.QUEUE_DIRECTION, clean).isEmpty())
    }

    @Test
    @DisplayName("queue-under-resource: a queue head inside the block, fixed by moving it out along its line")
    fun queueUnderResource() {
        val tucked = clean.queue("Cutter:Q") { it.copy(position = LayoutPoint(245.0, 200.0)) }
        val found = of(LayoutCheck.QUEUE_UNDER_RESOURCE, tucked).single()
        val fix = found.fix as LayoutFix.Move
        assertTrue(fix.x <= 230.0 - 6.0, "the head must clear the block's left edge (230) by half a spacing: ${fix.x}")
        assertEquals(200.0, fix.y)
        assertTrue(of(LayoutCheck.QUEUE_UNDER_RESOURCE, fix.applyTo(tucked)).isEmpty())
        assertTrue(of(LayoutCheck.QUEUE_UNDER_RESOURCE, clean).isEmpty())
    }

    @Test
    @DisplayName("queue-under-resource: a queue that, at a length it reaches, runs under another machine")
    fun aQueueRunsUnderAnotherMachine() {
        // Polisher:Q grows left from 505 twelve apart: its 21st to 23rd members fall on Cutter (230 to 270).
        val long = clean.queue("Polisher:Q") { it.copy(maxShown = 30) }
        val reaches = { n: Int -> run(AnimationEvent.QueueLengthChanged(6.0, "Polisher:Q", n), AnimationEvent.QueueLengthChanged(7.0, "Polisher:Q", 0)) }
        val found = of(LayoutCheck.QUEUE_UNDER_RESOURCE, long, reaches(30)).single()
        assertEquals("Polisher:Q", found.name)
        assertEquals("Cutter", found.other)
        assertEquals(null, found.fix, "whether to turn, shorten or move it is the author's call")
        assertTrue(of(LayoutCheck.QUEUE_UNDER_RESOURCE, long, reaches(20)).isEmpty(), "twenty stay clear of the Cutter")
        assertTrue(
            of(LayoutCheck.QUEUE_UNDER_RESOURCE, long.queue("Polisher:Q") { it.copy(maxShown = 20) }, reaches(30)).isEmpty(),
            "only the members drawn count"
        )
        // A queue grown back across its own machine is the queue-direction defect, reported there with its fix.
        val inward = clean.queue("Cutter:Q") { it.copy(growthDegrees = 0.0, maxShown = 6) }
        val cutterReaches = run(AnimationEvent.QueueLengthChanged(6.0, "Cutter:Q", 6), AnimationEvent.QueueLengthChanged(7.0, "Cutter:Q", 0))
        assertTrue(of(LayoutCheck.QUEUE_UNDER_RESOURCE, inward, cutterReaches).isEmpty(), "its own machine is not another's")
        assertEquals(1, of(LayoutCheck.QUEUE_DIRECTION, inward, cutterReaches).size)
    }

    @Test
    @DisplayName("mover-on-resource: a place where movers stand inside a machine, fixed by moving the machine and its queue")
    fun moverOnResource() {
        val withMover = clean.copy(
            movableResources = listOf(MovableResourceLayoutElement("Worker", color = "#1f77b4", size = 16.0, position = LayoutPoint(400.0, 320.0))),
            locations = listOf(LocationLayoutElement("CutterBay", LayoutPoint(250.0, 200.0))),
            labels = clean.labels + ElementLabel(ElementKind.LOCATION, "CutterBay", visible = false),
        )
        val found = of(LayoutCheck.MOVER_ON_RESOURCE, withMover).single()
        assertEquals("Cutter", found.name)
        val fixed = found.fix!!.applyTo(withMover)
        val cutter = fixed.resources.first { it.resourceName == "Cutter" }
        val queue = fixed.queues.first { it.queueName == "Cutter:Q" }
        assertEquals(cutter.position.y, queue.position.y, 1e-9, "the queue moves with its machine")
        assertTrue(of(LayoutCheck.MOVER_ON_RESOURCE, fixed).isEmpty())
        val apart = withMover.copy(locations = listOf(LocationLayoutElement("CutterBay", LayoutPoint(250.0, 260.0))))
        assertTrue(of(LayoutCheck.MOVER_ON_RESOURCE, apart).isEmpty())
    }

    @Test
    @DisplayName("elements-overlap: two machines drawn over one another")
    fun elementsOverlap() {
        val stacked = clean.resourceAt("Polisher", 270.0, 200.0)
        val found = of(LayoutCheck.ELEMENTS_OVERLAP, stacked).single()
        assertEquals(setOf("Cutter", "resource Polisher"), setOf(found.name, found.other))
        assertTrue(of(LayoutCheck.ELEMENTS_OVERLAP, clean).isEmpty())
    }

    @Test
    @DisplayName("display-over-elements: a bar drawn over a machine")
    fun displayOverElements() {
        val bar = BarDisplayElement("WIP", LayoutPoint(530.0, 190.0), width = 120.0, height = 20.0, label = "WIP")
        val found = of(LayoutCheck.DISPLAY_OVER_ELEMENTS, clean.copy(bars = listOf(bar))).single()
        assertEquals("WIP", found.name)
        assertEquals("resource Polisher", found.other)
        val clear = clean.copy(bars = listOf(bar.copy(position = LayoutPoint(530.0, 330.0))))
        assertTrue(of(LayoutCheck.DISPLAY_OVER_ELEMENTS, clear).isEmpty())
    }

    @Test
    @DisplayName("label-overlap: a place's name on its machine's name, fixed by hiding the place's")
    fun labelOverlap() {
        val named = clean.copy(locations = listOf(LocationLayoutElement("CutterBay", LayoutPoint(250.0, 200.0))))
        val found = of(LayoutCheck.LABEL_OVERLAP, named).single()
        assertEquals(LayoutFix.HideName(ElementKind.LOCATION, "CutterBay"), found.fix)
        assertTrue(of(LayoutCheck.LABEL_OVERLAP, found.fix!!.applyTo(named)).isEmpty())
        assertTrue(of(LayoutCheck.LABEL_OVERLAP, clean).isEmpty())
    }

    @Test
    @DisplayName("label-overlap: judged in a view, a label its hidden layer leaves out of the picture is not judged")
    fun labelOverlapInAView() {
        val named = clean.copy(locations = listOf(LocationLayoutElement("CutterBay", LayoutPoint(250.0, 200.0))))
        val bay = ksl.app.animation.layout.MemberRef(ksl.app.animation.layout.MemberKind.LOCATION, "CutterBay")
        val presentation = ksl.app.animation.layout.LayoutPresentation(
            layers = listOf(ksl.app.animation.layout.LayoutLayer("Bays", members = listOf(bay))),
            views = listOf(ksl.app.animation.layout.LayoutView("Machines", hiddenLayers = listOf("Bays"))),
        )
        val source = AnimationSource(named, AnimationTraceHeader(), run(), presentation = presentation)
        assertEquals(1, LayoutDiagnostics.check(source).count { it.check == LayoutCheck.LABEL_OVERLAP }, "the whole layout has it")
        assertTrue(LayoutDiagnostics.check(source, "Machines").none { it.check == LayoutCheck.LABEL_OVERLAP }, "the view hides the bay")
    }

    @Test
    @DisplayName("label-over-block: a place's name on a machine's block, fixed by hiding the name")
    fun labelOverBlock() {
        val named = clean.copy(locations = listOf(LocationLayoutElement("Bay", LayoutPoint(550.0, 205.0))))
        val found = of(LayoutCheck.LABEL_OVER_BLOCK, named).single()
        assertEquals("name of location Bay", found.name)
        assertEquals("resource Polisher", found.other)
        assertEquals(LayoutFix.HideName(ElementKind.LOCATION, "Bay"), found.fix)
        assertTrue(of(LayoutCheck.LABEL_OVER_BLOCK, found.fix!!.applyTo(named)).isEmpty())
    }

    @Test
    @DisplayName("label-over-block: a machine's own name and count sit on its block, and are not judged")
    fun aMachinesOwnLabelsAreOnItsBlock() {
        val counted = clean.copy(resources = clean.resources.map { it.copy(showValue = true) })
        assertTrue(of(LayoutCheck.LABEL_OVER_BLOCK, counted).isEmpty())
    }

    @Test
    @DisplayName("label-over-block: a queue's count on its machine is found, with no fix, since a count is not hidden")
    fun aQueueCountOnItsMachine() {
        val onIt = clean.queue("Cutter:Q") { it.copy(position = LayoutPoint(250.0, 200.0), growthDegrees = 270.0) }
        val found = of(LayoutCheck.LABEL_OVER_BLOCK, onIt).single()
        assertEquals("value of queue Cutter:Q", found.name)
        assertEquals("resource Cutter", found.other)
        assertEquals(null, found.fix)
    }

    @Test
    @DisplayName("label-over-block: a mover's name passing over a machine during the run is movement, not a defect")
    fun aMoverPassingOverAMachine() {
        // The worker rests clear of the machines, drives onto the polisher, waits there, and drives back.
        val withMover = clean.copy(
            movableResources = listOf(MovableResourceLayoutElement("Worker", color = "#1f77b4", size = 16.0, position = LayoutPoint(400.0, 320.0))),
        )
        val there = run(
            AnimationEvent.SpatialElementMoved(2.0, "Worker", 400.0, 320.0, 0.0, 550.0, 205.0, 0.0, velocity = 150.0, duration = 1.0, arrivalTime = 3.0),
            AnimationEvent.SpatialElementMoveCompleted(3.0, "Worker", 550.0, 205.0),
            AnimationEvent.SpatialElementMoved(7.0, "Worker", 550.0, 205.0, 0.0, 400.0, 320.0, 0.0, velocity = 150.0, duration = 1.0, arrivalTime = 8.0),
            AnimationEvent.SpatialElementMoveCompleted(8.0, "Worker", 400.0, 320.0),
        )
        assertTrue(of(LayoutCheck.LABEL_OVER_BLOCK, withMover, there).isEmpty(), of(LayoutCheck.LABEL_OVER_BLOCK, withMover, there).toString())
        // At rest on the machine, its name is on the block for good.
        val parked = withMover.copy(movableResources = withMover.movableResources.map { it.copy(position = LayoutPoint(550.0, 205.0)) })
        assertEquals("name of mover Worker", of(LayoutCheck.LABEL_OVER_BLOCK, parked).single().name)
    }

    @Test
    @DisplayName("label-over-block: a storage's block counts too")
    fun labelOverAStorage() {
        val stored = clean.copy(
            storages = listOf(ksl.app.animation.layout.StorageLayoutElement("Rack", LayoutPoint(400.0, 320.0))),
            // A storage is placed by its top-left corner: the dock is at its middle.
            locations = listOf(LocationLayoutElement("Dock", LayoutPoint(480.0, 350.0))),
        )
        val found = of(LayoutCheck.LABEL_OVER_BLOCK, stored).single()
        assertEquals("storage Rack", found.other)
    }

    @Test
    @DisplayName("label-over-block: a label grazing a block's edge is not on it")
    fun aGrazeIsNotOnTheBlock() {
        // The place sits just below the polisher (whose block ends at y 220), its name drawn above it: the top of
        // the name dips under the block's lower edge. A few units higher, the block covers the name.
        fun bayAt(y: Double) = clean.copy(locations = listOf(LocationLayoutElement("Bay", LayoutPoint(550.0, y))))
        assertTrue(of(LayoutCheck.LABEL_OVER_BLOCK, bayAt(228.0)).isEmpty(), of(LayoutCheck.LABEL_OVER_BLOCK, bayAt(228.0)).toString())
        assertEquals(1, of(LayoutCheck.LABEL_OVER_BLOCK, bayAt(222.0)).size)
    }

    @Test
    @DisplayName("label-overlap: two different collisions between the same two elements are two findings")
    fun labelOverlapsBetweenOnePairAreApart() {
        // The queue's name lands on the machine's count, and the queue's count on the machine's name, far apart.
        // (Offsets are in pixels from the element, so the queue is anchored where the machine is.)
        val crossed = clean.queue("Cutter:Q") { it.copy(position = LayoutPoint(250.0, 200.0)) }.copy(
            resources = clean.resources.map { if (it.resourceName == "Cutter") it.copy(showValue = true) else it },
            labels = listOf(
                ElementLabel(ElementKind.RESOURCE, "Cutter", dx = 0.0, dy = -80.0, valueDx = 0.0, valueDy = 80.0),
                ElementLabel(ElementKind.QUEUE, "Cutter:Q", dx = 0.0, dy = 80.0, valueDx = 0.0, valueDy = -80.0),
                ElementLabel(ElementKind.QUEUE, "Polisher:Q", visible = false),
            )
        )
        val found = of(LayoutCheck.LABEL_OVERLAP, crossed)
        assertEquals(2, found.size, found.joinToString("\n") { it.message })
        assertEquals(2, found.map { it.key }.toSet().size)
    }

    @Test
    @DisplayName("state-color: a mover in the busy colour, fixed with a colour no state uses")
    fun stateColor() {
        val red = clean.copy(movableResources = listOf(MovableResourceLayoutElement("Worker", color = "#d62728", position = LayoutPoint(400.0, 320.0))))
        val found = of(LayoutCheck.STATE_COLOR, red).single()
        assertEquals("Worker", found.name)
        assertEquals("busy", found.other)
        assertTrue(of(LayoutCheck.STATE_COLOR, found.fix!!.applyTo(red)).isEmpty())
        val blue = red.copy(movableResources = listOf(MovableResourceLayoutElement("Worker", color = "#1f77b4", position = LayoutPoint(400.0, 320.0))))
        assertTrue(of(LayoutCheck.STATE_COLOR, blue).isEmpty())
    }

    @Test
    @DisplayName("state-color: an entity type in the busy colour disappears on a busy machine")
    fun entityStateColor() {
        val red = clean.copy(objectClasses = listOf(ObjectClassDefinition("Part", color = "#d62728")))
        assertEquals("Part", of(LayoutCheck.STATE_COLOR, red).single().name)
        assertTrue(of(LayoutCheck.STATE_COLOR, clean.copy(objectClasses = listOf(ObjectClassDefinition("Part", color = "#1f77b4")))).isEmpty())
    }

    @Test
    @DisplayName("state-color: a guided cart is never drawn charging, so orange is free for it")
    fun guidedCartMayBeOrange() {
        val orange = clean.copy(guidedTransporters = listOf(GuidedTransporterLayoutElement("Cart", color = "#ff7f0e")))
        assertTrue(of(LayoutCheck.STATE_COLOR, orange).isEmpty())
        val red = clean.copy(guidedTransporters = listOf(GuidedTransporterLayoutElement("Cart", color = "#d62728")))
        assertEquals("Cart", of(LayoutCheck.STATE_COLOR, red).single().name, "red is blocked")
    }

    @Test
    @DisplayName("too-small: machines that are specks in a wide arrangement")
    fun tooSmall() {
        val specks = clean.copy(resources = clean.resources.map { it.copy(size = 4.0) })
            .resourceAt("Polisher", 2_000.0, 200.0).queue("Polisher:Q") { it.copy(position = LayoutPoint(1_995.0, 200.0)) }
        assertEquals(1, of(LayoutCheck.TOO_SMALL, specks).size)
        assertTrue(of(LayoutCheck.TOO_SMALL, clean).isEmpty())
    }

    @Test
    @DisplayName("queue-too-short: a queue that gets longer than it is drawn, fixed by drawing it to its peak")
    fun queueTooShort() {
        val events = run(AnimationEvent.QueueLengthChanged(6.0, "Polisher:Q", 6), AnimationEvent.QueueLengthChanged(7.0, "Polisher:Q", 0))
        val found = of(LayoutCheck.QUEUE_TOO_SHORT, clean, events).single()
        assertEquals(6, (found.fix as LayoutFix.Queue).maxShown)
        assertEquals(6.0, found.time)
        assertTrue(of(LayoutCheck.QUEUE_TOO_SHORT, clean.queue("Polisher:Q") { it.copy(maxShown = 6) }, events).isEmpty())
    }

    @Test
    @DisplayName("queue-too-long: a queue drawn far longer than it ever gets")
    fun queueTooLong() {
        val long = clean.queue("Cutter:Q") { it.copy(maxShown = 10) }
        val found = of(LayoutCheck.QUEUE_TOO_LONG, long).single()
        assertEquals(FindingSeverity.ADVICE, found.severity)
        assertEquals(1, (found.fix as LayoutFix.Queue).maxShown)
        assertTrue(of(LayoutCheck.QUEUE_TOO_LONG, clean).isEmpty())
    }

    @Test
    @DisplayName("missing-route: a move between two placed places with nothing drawn, fixed by drawing it")
    fun missingRoute() {
        val move = AnimationEvent.MoveStarted(
            simTime = 4.5, entityId = 1L, fromX = Double.NaN, fromY = Double.NaN, toX = Double.NaN, toY = Double.NaN,
            velocity = 1.0, duration = 0.5, arrivalTime = 5.0, fromLocationName = "A", toLocationName = "B"
        )
        val places = clean.copy(
            locations = listOf(LocationLayoutElement("A", LayoutPoint(250.0, 300.0)), LocationLayoutElement("B", LayoutPoint(550.0, 300.0))),
            labels = clean.labels + ElementLabel(ElementKind.LOCATION, "A", visible = false) + ElementLabel(ElementKind.LOCATION, "B", visible = false),
        )
        val found = of(LayoutCheck.MISSING_ROUTE, places, run(move)).single()
        assertEquals(LayoutFix.Route(AnchorRef.location("A"), AnchorRef.location("B")), found.fix)
        assertTrue(of(LayoutCheck.MISSING_ROUTE, found.fix!!.applyTo(places), run(move)).isEmpty())
        val drawn = places.copy(paths = listOf(PathDefinition("B to A", listOf(LayoutPoint(550.0, 300.0), LayoutPoint(250.0, 300.0)))))
        assertTrue(of(LayoutCheck.MISSING_ROUTE, drawn, run(move)).isEmpty())
    }

    @Test
    @DisplayName("without a run, only what shows at rest is checked")
    fun withoutARun() {
        val inward = clean.queue("Cutter:Q") { it.copy(growthDegrees = 0.0, maxShown = 30) }.resourceAt("Polisher", 270.0, 200.0)
        val found = findings(inward, emptyList()).map { it.check }.toSet()
        assertEquals(setOf(LayoutCheck.ELEMENTS_OVERLAP), found, "direction and length need the run; an overlap does not")
    }

    // ── Tidy ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("Tidy makes the fixes and reports what it made and what is left")
    fun tidyFixes() {
        val events = run(AnimationEvent.QueueLengthChanged(6.0, "Polisher:Q", 5), AnimationEvent.QueueLengthChanged(7.0, "Polisher:Q", 0))
        val untidy = clean.queue("Cutter:Q") { it.copy(growthDegrees = 0.0) }
            .copy(locations = listOf(LocationLayoutElement("CutterBay", LayoutPoint(250.0, 200.0))))
            .resourceAt("Polisher", 650.0, 200.0).queue("Polisher:Q") { it.copy(position = LayoutPoint(605.0, 200.0)) }
            .copy(bars = listOf(BarDisplayElement("WIP", LayoutPoint(630.0, 190.0), label = "WIP")))
        val outcome = LayoutDiagnostics.tidy(AnimationSource(untidy, AnimationTraceHeader(), events))
        assertEquals(
            setOf(LayoutCheck.QUEUE_DIRECTION, LayoutCheck.LABEL_OVERLAP, LayoutCheck.QUEUE_TOO_SHORT),
            outcome.applied.map { it.check }.toSet()
        )
        assertEquals(listOf(LayoutCheck.DISPLAY_OVER_ELEMENTS), outcome.remaining.map { it.check }, "a display's place is a person's call")
        assertEquals(outcome.remaining.map { it.key }, findings(outcome.layout, events).map { it.key })
    }

    @Test
    @DisplayName("Tidy makes each fix as the layout stands, not as it stood before the fixes before it")
    fun tidyFixesTheCurrentLayout() {
        // Turning the queue away, then drawing it to its peak: the second fix must keep the first one's turn.
        val events = run(AnimationEvent.QueueLengthChanged(2.0, "Cutter:Q", 6), AnimationEvent.QueueLengthChanged(3.0, "Cutter:Q", 0))
        val inward = clean.queue("Cutter:Q") { it.copy(growthDegrees = 0.0) }
        val outcome = LayoutDiagnostics.tidy(AnimationSource(inward, AnimationTraceHeader(), events))
        assertEquals(setOf(LayoutCheck.QUEUE_DIRECTION, LayoutCheck.QUEUE_TOO_SHORT), outcome.applied.map { it.check }.toSet(), outcome.remaining.toString())
        val q = outcome.layout.queues.first { it.queueName == "Cutter:Q" }
        assertEquals(180.0 to 6, q.growthDegrees to q.maxShown)
    }

    @Test
    @DisplayName("display-over-elements: a display over two elements is a finding for each")
    fun displayOverTwoElements() {
        val wide = BarDisplayElement("WIP", LayoutPoint(230.0, 190.0), width = 360.0, height = 20.0, label = "WIP")
        val found = of(LayoutCheck.DISPLAY_OVER_ELEMENTS, clean.copy(bars = listOf(wide)))
        assertTrue(setOf("resource Cutter", "resource Polisher").all { r -> found.any { it.other == r } }, found.toString())
    }

    @Test
    @DisplayName("Tidy leaves a fix unmade when it would bring a defect the layout did not have")
    fun tidyNeverMakesItWorse() {
        // Drawing the queue to its peak of ten would run its line into the bar beside it.
        val events = run(AnimationEvent.QueueLengthChanged(6.0, "Polisher:Q", 10), AnimationEvent.QueueLengthChanged(7.0, "Polisher:Q", 0))
        val crowded = clean.copy(bars = listOf(BarDisplayElement("WIP", LayoutPoint(400.0, 190.0), width = 60.0, label = "W")))
        val before = findings(crowded, events)
        assertEquals(listOf(LayoutCheck.QUEUE_TOO_SHORT), before.map { it.check })
        val outcome = LayoutDiagnostics.tidy(AnimationSource(crowded, AnimationTraceHeader(), events))
        assertTrue(outcome.applied.isEmpty(), "the fix would cover the queue with the bar: ${outcome.applied}")
        assertEquals(crowded, outcome.layout)
        assertNotNull(outcome.remaining.single().fix, "the finding stays, with its fix for a person to weigh")
    }

    @Test
    @DisplayName("an area's member drawn outside its boundary, and a thing inside an area it is not in, are found")
    fun areaMembership() {
        val layout = AnimationLayout(
            queues = listOf(QueueLayoutElement("A:Q", LayoutPoint(100.0, 100.0)), QueueLayoutElement("B:Q", LayoutPoint(150.0, 110.0))),
            resources = listOf(ResourceLayoutElement("A", LayoutPoint(400.0, 100.0))),
        )
        val a = ksl.app.animation.layout.MemberRef(ksl.app.animation.layout.MemberKind.QUEUE, "A:Q")
        val r = ksl.app.animation.layout.MemberRef(ksl.app.animation.layout.MemberKind.RESOURCE, "A")
        val presentation = ksl.app.animation.layout.LayoutPresentation(
            areas = listOf(
                ksl.app.animation.layout.LayoutArea("Shop", members = listOf(a, r),
                    boundary = ksl.app.animation.layout.WorldRect(50.0, 50.0, 200.0, 150.0)),
            )
        )
        val findings = LayoutDiagnostics.check(AnimationSource(layout, AnimationTraceHeader(), emptyList(), presentation = presentation))
        val outside = findings.single { it.check == LayoutCheck.OUTSIDE_ITS_AREA }
        assertEquals("resource" to "A", outside.kind to outside.name)
        val inside = findings.single { it.check == LayoutCheck.INSIDE_ANOTHER_AREA }
        assertEquals("queue" to "B:Q", inside.kind to inside.name)
        assertEquals("Shop", inside.other)

        val none = LayoutDiagnostics.check(AnimationSource(layout, AnimationTraceHeader(), emptyList()))
        assertTrue(none.none { it.check == LayoutCheck.OUTSIDE_ITS_AREA || it.check == LayoutCheck.INSIDE_ANOTHER_AREA })
    }

    @Test
    @DisplayName("a turned storage is judged where it is drawn: its overlaps, and whether it is inside its area")
    fun aTurnedStorageIsJudgedWhereItIsDrawn() {
        // 100 by 40 at (100, 100), turned a quarter about its middle (150, 120): drawn over x 130-170, y 70-170.
        val layout = AnimationLayout(
            storages = listOf(ksl.app.animation.layout.StorageLayoutElement("Bench", LayoutPoint(100.0, 100.0), width = 100.0, height = 40.0)),
            resources = listOf(ResourceLayoutElement("Lathe", LayoutPoint(150.0, 163.0), size = 10.0)),
        )
        val bench = ksl.app.animation.layout.MemberRef(ksl.app.animation.layout.MemberKind.STORAGE, "Bench")
        val area = ksl.app.animation.layout.LayoutArea("Bay", members = listOf(bench), boundary = ksl.app.animation.layout.WorldRect(125.0, 65.0, 175.0, 175.0))
        fun findings(turn: Double?) = LayoutDiagnostics.check(
            AnimationSource(layout, AnimationTraceHeader(), emptyList(), presentation = ksl.app.animation.layout.LayoutPresentation(
                areas = listOf(area),
                appearance = listOfNotNull(turn?.let { ksl.app.animation.layout.ElementAppearance(bench.kind, bench.name, rotation = it) }),
            ))
        ).map { it.check }
        val flat = findings(null)
        assertTrue(LayoutCheck.OUTSIDE_ITS_AREA in flat && LayoutCheck.ELEMENTS_OVERLAP !in flat, flat.toString())
        val turned = findings(90.0)
        assertTrue(LayoutCheck.OUTSIDE_ITS_AREA !in turned, "turned, it lies within its area: $turned")
        assertTrue(LayoutCheck.ELEMENTS_OVERLAP in turned, "turned, it runs under the lathe: $turned")
    }

    @Test
    @DisplayName("hidden-behind: judged in the isometric view, a queue standing right behind its machine's block")
    fun hiddenBehindInTheIsometricView() {
        // The queue's head sits just behind the cutter's far corner, so seen from the near corner the block covers it.
        val behind = clean.queue("Cutter:Q") { it.copy(position = LayoutPoint(222.0, 172.0), growthDegrees = 225.0) }
        fun hidden(layout: AnimationLayout, projection: ksl.app.animation.layout.ViewProjection?) =
            LayoutDiagnostics.check(AnimationSource(layout, AnimationTraceHeader(), run()), projection = projection)
                .filter { it.check == LayoutCheck.HIDDEN_BEHIND }
        val found = hidden(behind, ksl.app.animation.layout.ViewProjection.ISOMETRIC).single()
        assertEquals("queue" to "Cutter:Q", found.kind to found.name)
        assertEquals("Cutter", found.other)
        assertEquals(1.0, found.time, "first seen when the part joins the queue")
        assertEquals(emptyList(), hidden(behind, null), "plan view hides nothing behind anything")
        assertEquals(emptyList(), hidden(clean, ksl.app.animation.layout.ViewProjection.ISOMETRIC), "a queue in front of its machine is seen")
        val view = ksl.app.animation.layout.LayoutView("Corner", projection = ksl.app.animation.layout.ViewProjection.ISOMETRIC)
        val byView = LayoutDiagnostics.check(
            AnimationSource(behind, AnimationTraceHeader(), run(), presentation = ksl.app.animation.layout.LayoutPresentation(views = listOf(view))),
            view = "Corner",
        )
        assertTrue(byView.any { it.check == LayoutCheck.HIDDEN_BEHIND }, "a view stating isometric is judged isometric")
        // Seen from the opposite corner the queue stands in front of the machine, so nothing hides it.
        val opposite = view.copy(name = "Far").withCorner(ksl.app.animation.layout.ViewCorner.NORTH_WEST)
        val fromFar = LayoutDiagnostics.check(
            AnimationSource(behind, AnimationTraceHeader(), run(), presentation = ksl.app.animation.layout.LayoutPresentation(views = listOf(opposite))),
            view = "Far",
        )
        assertTrue(fromFar.none { it.check == LayoutCheck.HIDDEN_BEHIND && it.name == "Cutter:Q" }, "judged from the corner the view is seen from: $fromFar")
    }

    @Test
    @DisplayName("a view stating isometric is judged by the plan checks exactly as in plan; only hidden-behind is added")
    fun anIsometricViewKeepsThePlanChecks() {
        // Two machines with long names closing in on each other: whether their labels collide depends on the framing,
        // and between these gaps they begin to.
        for (gap in 30..50) {
            val layout = clean.resourceAt("Polisher", 250.0 + gap, 200.0).copy(labels = clean.labels + listOf(
                ElementLabel(ElementKind.RESOURCE, "Cutter", text = "Cutter of the long name"),
                ElementLabel(ElementKind.RESOURCE, "Polisher", text = "Polisher of the long name"),
            ))
            fun judged(projection: ksl.app.animation.layout.ViewProjection) = LayoutDiagnostics.check(
                AnimationSource(layout, AnimationTraceHeader(), run(), presentation = ksl.app.animation.layout.LayoutPresentation(
                    views = listOf(ksl.app.animation.layout.LayoutView("Corner", projection = projection)))),
                view = "Corner",
            ).filter { it.check != LayoutCheck.HIDDEN_BEHIND }.map { it.key }
            assertEquals(judged(ksl.app.animation.layout.ViewProjection.PLAN), judged(ksl.app.animation.layout.ViewProjection.ISOMETRIC), "gap $gap")
        }
    }
}

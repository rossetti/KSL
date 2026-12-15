package ksl.app.animation.layout

import ksl.animation.AnimationInventory
import ksl.animation.ValidationIssue
import ksl.modeling.entity.HoldQueue
import ksl.modeling.entity.ResourceWithQ
import ksl.modeling.spatial.DistancesModel
import ksl.modeling.variable.Counter
import ksl.modeling.variable.Response
import ksl.simulation.Model
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The layout's validation against a model, the starter scaffold, and the distance-model placement. */
class LayoutValidationTest {

    private fun buildModel(): Model {
        val m = Model("valModel")
        ResourceWithQ(m, "Worker")   // exposes "Worker" and "Worker:Q"
        HoldQueue(m, "WaitQ")
        Response(m, "SystemTime")
        Counter(m, "NumDone")
        return m
    }

    private fun at(x: Double = 0.0, y: Double = 0.0) = LayoutPoint(x, y)

    @Test
    fun `a correct layout validates clean`() {
        val m = buildModel()
        val layout = AnimationLayout(
            resources = listOf(ResourceLayoutElement("Worker", at(100.0, 100.0))),
            queues = listOf(QueueLayoutElement("Worker:Q", at(40.0, 100.0)), QueueLayoutElement("WaitQ", at(300.0, 100.0))),
            values = listOf(ValueDisplayElement("SystemTime", at())),
            bars = listOf(BarDisplayElement("NumDone", at())),
        )
        val report = layout.validateAgainst(m)
        assertTrue(report.isValid, report.toString())
    }

    @Test
    fun `unmatched bindings are flagged with a suggestion`() {
        val m = buildModel()
        val layout = AnimationLayout(
            resources = listOf(ResourceLayoutElement("Workr", at())),      // typo -> Worker
            queues = listOf(QueueLayoutElement("WaitQueue", at())),        // not a queue name
            values = listOf(ValueDisplayElement("SystemTim", at())),       // typo -> SystemTime
            stations = listOf(NetworkStationLayoutElement("Nowhere", at())), // a free-form marker, not checked
        )
        val report = layout.validateAgainst(m)
        assertFalse(report.isValid)
        val kinds = report.issues.map { it.kind }.toSet()
        assertTrue(ValidationIssue.Kind.UNMATCHED_RESOURCE in kinds)
        assertTrue(ValidationIssue.Kind.UNMATCHED_QUEUE in kinds)
        assertTrue(ValidationIssue.Kind.UNMATCHED_RESPONSE in kinds)
        assertTrue(report.issues.none { it.name == "Nowhere" }, "station markers are not model-validated")
        assertTrue(
            report.issues.any { it.name == "Workr" && it.message.contains("Worker") },
            "expected a 'did you mean Worker?' hint: $report"
        )
    }

    @Test
    fun `a movable-resource typo is flagged against the inventory`() {
        val inventory = AnimationInventory(movableResources = listOf("Forklift"))
        val layout = AnimationLayout(movableResources = listOf(MovableResourceLayoutElement("Forklfit"))) // typo
        val report = layout.validateAgainst(inventory)
        assertTrue(report.issues.any {
            it.kind == ValidationIssue.Kind.UNMATCHED_MOVABLE_RESOURCE && it.message.contains("Forklift")
        }, "expected a movable-resource mismatch with a hint: $report")
    }

    @Test
    fun `the scaffold is populated and self-consistent`() {
        val m = buildModel()
        val layout = m.scaffoldLayout()
        assertTrue(layout.resources.any { it.resourceName == "Worker" })
        assertTrue(layout.queues.any { it.queueName == "Worker:Q" }, "a resource's queue is placed with it")
        assertTrue(layout.queues.any { it.queueName == "WaitQ" }, "a standalone queue is placed")
        assertTrue(layout.values.isEmpty(), "responses and counters are left for the author to add")
        assertTrue(layout.validateAgainst(m).isValid, layout.validateAgainst(m).toString())
    }

    @Test
    fun `the scaffold records the model's base time unit`() {
        val m = buildModel()
        assertEquals(m.baseTimeUnit.name, m.scaffoldLayout().baseTimeUnit)
    }

    @Test
    fun `a resource's queue head sits ahead of it and its line grows away from the server`() {
        val layout = buildModel().scaffoldLayout()
        val server = layout.resources.single { it.resourceName == "Worker" }.position
        val queue = layout.queues.single { it.queueName == "Worker:Q" }
        assertEquals(180.0, queue.growthDegrees)
        assertEquals(server.x - 60.0, queue.position.x, 1e-9)
        assertEquals(server.y, queue.position.y, 1e-9)
    }

    @Test
    fun `proposeCoordinates places every location of a distance model in the box`() {
        val dm = DistancesModel()
        val a = dm.Location("A"); val b = dm.Location("B"); val c = dm.Location("C")
        dm.addDistance(a, b, 10.0, symmetric = true)
        dm.addDistance(b, c, 10.0, symmetric = true)
        dm.addDistance(a, c, 10.0, symmetric = true)
        val coords = dm.proposeCoordinates(800.0, 500.0, 60.0)
        assertEquals(setOf("A", "B", "C"), coords.keys)
        assertTrue(coords.values.all { it.x in 60.0..740.0 && it.y in 60.0..440.0 }, "inside the margins: $coords")
    }

    @Test
    fun `proposeCoordinates handles a sparse distance model without throwing`() {
        val dm = DistancesModel()
        val enter = dm.Location("Enter"); val s1 = dm.Location("S1"); val s2 = dm.Location("S2")
        // A tandem chain: only consecutive hops are defined; (Enter, S2) is not in the model.
        dm.addDistance(enter, s1, 10.0, symmetric = true)
        dm.addDistance(s1, s2, 10.0, symmetric = true)
        val coords = dm.proposeCoordinates()
        assertEquals(setOf("Enter", "S1", "S2"), coords.keys)
        assertTrue(coords.values.all { it.x.isFinite() && it.y.isFinite() }, "every location gets finite coordinates: $coords")
    }
}

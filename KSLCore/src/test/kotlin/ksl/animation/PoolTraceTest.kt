package ksl.animation

import kotlinx.serialization.json.Json
import ksl.modeling.entity.Resource
import ksl.modeling.entity.ResourceDepot
import ksl.modeling.entity.ResourcePool
import ksl.modeling.entity.guiderules.RuleModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.MovableResourceDepot
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 *  The trace of pools and depots: each depot's definition and every pool's members at each replication's start, a
 *  membership event for each move between pools, the inventory records, and the restatement in a windowed
 *  capture's opening keyframe.
 */
class PoolTraceTest {

    /** Depot A with two spaces holding R1 and R2, and pool P holding R3. */
    private class Setup(name: String) {
        val m = RuleModel(name)
        val r1 = Resource(m, "R1")
        val r2 = Resource(m, "R2")
        val r3 = Resource(m, "R3")
        val a = ResourceDepot(m, 2, listOf(r1, r2), "A")
        val p = ResourcePool(m, listOf(r3), "P")
    }

    private fun capture(m: RuleModel, length: Double, reps: Int = 1, spec: CaptureSpec = CaptureSpec()): List<AnimationEvent> {
        m.model.numberOfReplications = reps
        m.model.lengthOfReplication = length
        val text = StringWriter()
        AnimationCapture(m.model, JsonLinesAnimationOutput(text), capturedReplications = null, captureSpec = spec)
            .use { m.model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }

    /** The pool and depot events of [events], as short strings, each replication's start marked. */
    private fun poolLines(events: List<AnimationEvent>): List<String> = events.mapNotNull { e ->
        when (e) {
            is AnimationEvent.ReplicationStarted -> "rep ${e.replicationNumber}"
            is AnimationEvent.DepotDefined -> "depot ${e.name} pool=${e.poolName} spaces=${e.spaces} take=${e.takeQueueName} return=${e.returnQueueName} at=${e.locationName}"
            is AnimationEvent.PoolMembershipChanged -> "${e.simTime} ${e.resourceName} ${e.fromPool}->${e.toPool}"
            else -> null
        }
    }

    @Test
    @DisplayName("Each replication starts with the depots and the declared members, and each move between pools is written")
    fun replicationStartAndMoves() {
        val s = Setup("Moves")
        s.m.plan { at(1.0) { s.a.transfer(s.r1, s.p) } }
        val lines = poolLines(capture(s.m, 5.0, reps = 2))
        val start = listOf(
            "depot A pool=A:Pool spaces=2 take=A:TakeQ return=A:ReturnQ at=null",
            "0.0 R1 null->A:Pool", "0.0 R2 null->A:Pool", "0.0 R3 null->P"
        )
        val moved = "1.0 R1 A:Pool->P"
        assertEquals(listOf("rep 1") + start + moved + listOf("rep 2") + start + moved, lines)
    }

    @Test
    @DisplayName("A run with other spaces writes them in the depot's definition")
    fun spacesOfTheRun() {
        val s = Setup("Spaces")
        s.a.spaces = 3
        val depot = capture(s.m, 1.0).filterIsInstance<AnimationEvent.DepotDefined>().single()
        assertEquals(3, depot.spaces)
    }

    @Test
    @DisplayName("A located depot names its location, and a release into another pool is written")
    fun locatedDepot() {
        val m = RuleModel("Located")
        val plane = Euclidean2DPlane().also { m.model.spatialModel = it }
        val north = plane.Point(0.0, 10.0, "North")
        val v1 = MovableResource(m, north, ConstantRV(1.0), "V1")
        val d = MovableResourceDepot(m, north, 1, ConstantRV(1.0), listOf(v1), "N")
        val other = MovableResourceDepot(m, north, 1, ConstantRV(1.0), name = "M")
        m.plan { actor("T") { val x = take(d); returnTo(x, other) } }
        val lines = poolLines(capture(m, 5.0))
        assertEquals(
            listOf(
                "rep 1",
                "depot N pool=N:Pool spaces=1 take=N:TakeQ return=N:ReturnQ at=North",
                "depot M pool=M:Pool spaces=1 take=M:TakeQ return=M:ReturnQ at=North",
                "0.0 V1 null->N:Pool",
                "0.0 V1 N:Pool->M:Pool"
            ),
            lines
        )
    }

    @Test
    @DisplayName("A capture that leaves out a pool and a depot writes nothing for them")
    fun selection() {
        val s = Setup("Selected")
        s.m.plan { at(1.0) { s.a.transfer(s.r2, s.p) } }
        val spec = CaptureSpec(
            exclude = listOf(
                ElementSelector(ElementKind.RESOURCE_DEPOT, "A"),
                ElementSelector(ElementKind.RESOURCE_POOL, "A:Pool")
            )
        )
        val lines = poolLines(capture(s.m, 5.0, spec = spec))
        // the move names both pools and is written because P is captured
        assertEquals(listOf("rep 1", "0.0 R3 null->P", "1.0 R2 A:Pool->P"), lines)
    }

    @Test
    @DisplayName("The inventory lists pools, a depot's own pool among them, and depots, and an older inventory still reads")
    fun inventory() {
        val s = Setup("Inventory")
        val inv = s.m.model.animationInventory()
        assertEquals(listOf(PoolInfo("A:Pool", false, listOf("R1", "R2")), PoolInfo("P", false, listOf("R3"))), inv.pools)
        assertEquals(listOf(DepotInfo("A", "A:Pool", 2, "A:TakeQ", "A:ReturnQ")), inv.depots)
        assertEquals(listOf("A:Pool", "P"), inv.namesOf(ElementKind.RESOURCE_POOL))
        assertEquals(listOf("A"), inv.namesOf(ElementKind.RESOURCE_DEPOT))
        val older = Json { ignoreUnknownKeys = true }.decodeFromString(AnimationInventory.serializer(), """{"queues":["Q"]}""")
        assertTrue(older.pools.isEmpty() && older.depots.isEmpty())
    }

    @Test
    @DisplayName("A windowed capture's opening keyframe restates each depot and places moved resources in their pools")
    fun keyframe() {
        val s = Setup("Keyframe")
        s.m.plan { at(1.0) { s.a.transfer(s.r1, s.p) } }
        val events = capture(s.m, 5.0, spec = CaptureSpec(captureWindow = CaptureWindow(2.0, 5.0)))
        val keyframe = poolLines(events.filter { it.simTime == 2.0 })
        assertEquals(
            listOf(
                "depot A pool=A:Pool spaces=2 take=A:TakeQ return=A:ReturnQ at=null",
                "2.0 R2 null->A:Pool", "2.0 R3 null->P", "2.0 R1 null->P"
            ),
            keyframe
        )
    }

    @Test
    @DisplayName("A located depot's resource left away by a terminated taker is written as leaving its pool")
    fun leftAwayIsWritten() {
        val m = RuleModel("LeftAway")
        val plane = Euclidean2DPlane().also { m.model.spatialModel = it }
        val north = plane.Point(0.0, 10.0, "North")
        val south = plane.Point(0.0, 0.0, "South")
        val v1 = MovableResource(m, north, ConstantRV(1.0), "V1")
        val d = MovableResourceDepot(m, north, 1, ConstantRV(1.0), listOf(v1), "N")
        var t: ksl.modeling.entity.ProcessModel.Entity? = null
        m.plan {
            t = actor("T") { take(d); move(v1, south); delay(100.0) }
            at(20.0) { t!!.terminateProcess() }
        }
        val lines = poolLines(capture(m, 30.0)).filter { it.startsWith("20.0") }
        assertEquals(listOf("20.0 V1 N:Pool->null"), lines)
    }
}

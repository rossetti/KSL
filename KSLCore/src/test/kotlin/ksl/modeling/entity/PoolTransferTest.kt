package ksl.modeling.entity

import ksl.modeling.entity.guiderules.RuleModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.MovableResource
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 *  A resource moves between pools during a run by `transfer`, under the rules `canTransfer` checks. Pool A starts
 *  with R1 and R2, pool B with R3.
 */
class PoolTransferTest {

    private class Setup(name: String) {
        val m = RuleModel(name)
        val r1 = Resource(m, "R1")
        val r2 = Resource(m, "R2")
        val r3 = Resource(m, "R3")
        val a = ResourcePool(m, listOf(r1, r2), "A")
        val b = ResourcePool(m, listOf(r3), "B")
        val qa = RequestQ(m, "AQ")
        val qb = RequestQ(m, "BQ")
    }

    @Test
    @DisplayName("A transfer is refused while the model is not running")
    fun refusedWhileNotRunning() {
        val s = Setup("NotRunning")
        assertFalse(s.a.canTransfer(s.r1, s.b))
        assertTrue(s.a.transferProblem(s.r1, s.b)!!.contains("not running"))
        val e = assertThrows<IllegalArgumentException> { s.a.transfer(s.r1, s.b) }
        assertTrue(e.message!!.contains("not running"))
    }

    @Test
    @DisplayName("Each membership rule refuses with its own reason")
    fun membershipRulesRefuse() {
        val s = Setup("Membership")
        val d = ResourcePool(s.m, listOf(s.r1), "D")
        val problems = mutableListOf<String?>()
        s.m.plan {
            at(1.0) {
                problems.add(s.a.transferProblem(s.r1, s.a))
                problems.add(s.a.transferProblem(s.r3, s.b))
                problems.add(d.transferProblem(s.r1, s.a))
            }
        }
        s.m.simulate(5.0)
        assertTrue(problems[0]!!.contains("pool it is in"), problems[0])
        assertTrue(problems[1]!!.contains("not a member of pool A"), problems[1])
        assertTrue(problems[2]!!.contains("already a member of pool A"), problems[2])
    }

    @Test
    @DisplayName("A movable resource placed in an ordinary pool is refused")
    fun movableResourceRefused() {
        val m = RuleModel("Movable")
        val plane = Euclidean2DPlane()
        m.model.spatialModel = plane
        val home = plane.Point(0.0, 0.0, "Home")
        val mover = MovableResource(m, home, ConstantRV(1.0), "Mover")
        val a = ResourcePool(m, listOf<Resource>(mover), "A")
        val b = ResourcePool(m, listOf(Resource(m, "R")), "B")
        var problem: String? = null
        m.plan { at(1.0) { problem = a.transferProblem(mover, b) } }
        m.simulate(5.0)
        assertTrue(problem!!.contains("MovableResource"), problem)
    }

    @Test
    @DisplayName("An allocated resource is refused; a busy resource moves by a release into")
    fun allocatedResourceRefused() {
        val s = Setup("Allocated")
        var problem: String? = null
        s.m.plan {
            actor("H") {
                val a = seize(s.a, queue = s.qa)
                delay(5.0)
                release(a)
            }
            at(1.0) { problem = s.a.transferProblem(s.r1, s.b) }
        }
        s.m.simulate(10.0)
        assertTrue(problem!!.contains("it is allocated"), problem)
        assertTrue(problem!!.contains("release into"), problem)
    }

    @Test
    @DisplayName("A resource with a waiting preemptor is refused")
    fun waitingPreemptorRefused() {
        val m = RuleModel("Preemptor")
        val r = Resource(m, "R")
        val a = ResourcePool(m, listOf(r), "A")
        val b = ResourcePool(m, listOf(Resource(m, "Other")), "B")
        val q = RequestQ(m, "Q")
        var problem: String? = null
        var settled = true
        m.plan {
            // R is failed, so P's preempt finds nothing to take and waits as a preemptor, holding nothing
            at(0.5) { r.fail() }
            actor("P") {
                delay(1.0)
                val x = preempt(r, queue = q)
                release(x)
            }
            at(2.0) {
                settled = r.isSettled
                problem = a.transferProblem(r, b)
            }
            at(3.0) { r.repair() }
        }
        m.simulate(10.0)
        assertFalse(settled)
        assertNotNull(problem)
        assertTrue(problem!!.contains("preemptors are waiting"), problem)
    }

    @Test
    @DisplayName("An idle resource moves and is offered at once to a request waiting for the new pool, not the old")
    fun idleResourceServesTheNewPool() {
        val s = Setup("Idle")
        s.m.plan {
            // A's request waits because both of A's members are held; B's request waits for R3, which is held
            actor("HA1") { val x = seize(s.a, queue = s.qa); delay(10.0); release(x) }
            actor("HA2") { val x = seize(s.a, queue = s.qa); delay(10.0); release(x) }
            actor("HB") { val x = seize(s.b, queue = s.qb); delay(10.0); release(x) }
            actor("WA") { delay(1.0); val x = seize(s.a, queue = s.qa); log.add("WA@$time"); release(x) }
            actor("WB") { delay(1.0); val x = seize(s.b, queue = s.qb); log.add("WB@$time ${x.allocations.single().myResource.name}"); release(x) }
        }
        // a fourth resource, idle, in a third pool, moves into B at 2
        val r4 = Resource(s.m, "R4")
        val c = ResourcePool(s.m, listOf(r4), "C")
        s.m.plan { at(2.0) { c.transfer(r4, s.b) } }
        s.m.simulate(20.0)
        assertEquals("WB@2.0 R4", s.m.log.first())
        assertTrue(s.m.log.contains("WA@10.0"))
        assertTrue(c.isInitialMember(r4))
    }

    @Test
    @DisplayName("A failed resource moves failed and serves the new pool when repaired")
    fun failedResourceMovesAndServesOnRepair() {
        val s = Setup("Failed")
        s.m.plan {
            actor("HB") { val x = seize(s.b, queue = s.qb); delay(10.0); release(x) }
            actor("WB") { delay(1.0); val x = seize(s.b, queue = s.qb); log.add("WB@$time ${x.allocations.single().myResource.name}"); release(x) }
            at(0.5) { s.r1.fail() }
            at(2.0) {
                s.a.transfer(s.r1, s.b)
                log.add("moved failed=${s.r1.isFailed}")
            }
            at(4.0) { s.r1.repair() }
        }
        s.m.simulate(20.0)
        assertEquals(listOf("moved failed=true", "WB@4.0 R1"), s.m.log)
    }

    @Test
    @DisplayName("An inactive resource moves and serves the new pool when its capacity returns")
    fun inactiveResourceMovesAndServesOnCapacityReturn() {
        val s = Setup("Inactive")
        s.m.plan {
            actor("HB") { val x = seize(s.b, queue = s.qb); delay(10.0); release(x) }
            actor("WB") { delay(1.0); val x = seize(s.b, queue = s.qb); log.add("WB@$time ${x.allocations.single().myResource.name}"); release(x) }
            at(0.5) { s.r1.changeCapacity(s.r1.CapacityChangeNotice(0)) }
            at(2.0) {
                s.a.transfer(s.r1, s.b)
                log.add("moved inactive=${s.r1.isInactive}")
            }
            at(4.0) { s.r1.changeCapacity(s.r1.CapacityChangeNotice(1)) }
        }
        s.m.simulate(20.0)
        assertEquals(listOf("moved inactive=true", "WB@4.0 R1"), s.m.log)
    }

    @Test
    @DisplayName("A resource in two pools leaves only the one it is transferred from")
    fun resourceInTwoPoolsLeavesOnlyOne() {
        val s = Setup("TwoPools")
        val d = ResourcePool(s.m, listOf(s.r1), "D")
        var inA = true
        var inD = false
        var inB = false
        s.m.plan {
            at(1.0) {
                s.a.transfer(s.r1, s.b)
                inA = s.a.isMember(s.r1)
                inD = d.isMember(s.r1)
                inB = s.b.isMember(s.r1)
            }
        }
        s.m.simulate(5.0)
        assertFalse(inA)
        assertTrue(inD)
        assertTrue(inB)
    }

    @Test
    @DisplayName("A transfer may be made from a process")
    fun transferFromAProcess() {
        val s = Setup("FromProcess")
        s.m.plan {
            actor("Mover") {
                delay(1.0)
                s.a.transfer(s.r2, s.b)
                log.add("moved@$time inB=${s.b.isMember(s.r2)}")
            }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("moved@1.0 inB=true"), s.m.log)
    }
}

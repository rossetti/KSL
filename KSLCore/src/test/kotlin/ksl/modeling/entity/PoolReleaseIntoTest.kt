package ksl.modeling.entity

import ksl.modeling.entity.guiderules.RuleModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 *  A process releases a pool allocation into another pool: every member it covered leaves the old pool, is
 *  released, joins the new pool and is offered to the new pool's waiting requests. Pool A starts with R1 and R2,
 *  pool B with R3.
 */
class PoolReleaseIntoTest {

    private class Setup(name: String, capacity1: Int = 1) {
        val m = RuleModel(name)
        val r1 = Resource(m, "R1", capacity = capacity1)
        val r2 = Resource(m, "R2")
        val r3 = Resource(m, "R3")
        val a = ResourcePool(m, listOf(r1, r2), "A")
        val b = ResourcePool(m, listOf(r3), "B")
        val qa = RequestQ(m, "AQ")
        val qb = RequestQ(m, "BQ")
    }

    @Test
    @DisplayName("The member leaves the old pool's count and is offered to the new pool's request, not the old pool's")
    fun memberServesTheNewPool() {
        val s = Setup("Into")
        s.m.plan {
            actor("H") {
                val x = seize(s.a, queue = s.qa)
                delay(2.0)
                release(x, into = s.b)
                log.add("H@$time A busy=${s.a.numBusyUnits.value} A has R1=${s.a.isMember(s.r1)} B has R1=${s.b.isMember(s.r1)}")
            }
            actor("HA2") { val x = seize(s.a, queue = s.qa); delay(10.0); release(x) }
            actor("HB") { val x = seize(s.b, queue = s.qb); delay(10.0); release(x) }
            actor("WA") { delay(1.0); val x = seize(s.a, queue = s.qa); log.add("WA@$time ${x.allocations.single().myResource.name}"); release(x) }
            actor("WB") { delay(1.0); val x = seize(s.b, queue = s.qb); log.add("WB@$time ${x.allocations.single().myResource.name}"); release(x) }
        }
        s.m.simulate(20.0)
        assertEquals("H@2.0 A busy=1.0 A has R1=false B has R1=true", s.m.log[0])
        assertEquals("WB@2.0 R1", s.m.log[1])
        assertEquals("WA@10.0 R2", s.m.log.last())
    }

    @Test
    @DisplayName("A release into the allocation's own pool is an ordinary release")
    fun intoTheOwnPoolIsAnOrdinaryRelease() {
        val s = Setup("Own")
        s.m.plan {
            actor("H") {
                val x = seize(s.a, queue = s.qa)
                delay(2.0)
                release(x, into = s.a)
                log.add("H@$time A has R1=${s.a.isMember(s.r1)} released=${x.isReleased}")
            }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("H@2.0 A has R1=true released=true"), s.m.log)
    }

    @Test
    @DisplayName("A member that would stay busy is refused, with nothing changed")
    fun memberThatWouldStayBusyIsRefused() {
        val s = Setup("StaysBusy", capacity1 = 2)
        s.m.plan {
            actor("H") {
                val x = seize(s.a, queue = s.qa)
                val y = seize(s.a, queue = s.qa)
                log.add("same=${x.allocations.single().myResource === y.allocations.single().myResource}")
                val e = assertThrows<IllegalArgumentException> { release(x, into = s.b) }
                log.add(if (e.message!!.contains("other allocations")) "refused" else e.message!!)
                log.add("A has R1=${s.a.isMember(s.r1)} busy=${s.r1.numBusy} B has R1=${s.b.isMember(s.r1)}")
                release(x)
                release(y)
            }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("same=true", "refused", "A has R1=true busy=2 B has R1=false"), s.m.log)
    }

    @Test
    @DisplayName("An allocation partly released on its own is refused")
    fun partlyReleasedIsRefused() {
        val s = Setup("Partly")
        s.m.plan {
            actor("H") {
                val x = seize(s.a, amountNeeded = 2, queue = s.qa)
                release(x.allocations.first())
                log.add("can=${x.canReleaseInto(s.b)} ${x.releaseIntoProblem(s.b)}")
                release(x.allocations.last())
            }
        }
        s.m.simulate(5.0)
        assertTrue(s.m.log.single().startsWith("can=false"), s.m.log.single())
        assertTrue(s.m.log.single().contains("released on its own"), s.m.log.single())
    }

    @Test
    @DisplayName("A member whose units are lent to a preemptor is refused, since it would stay busy")
    fun memberWithLoansIsRefused() {
        val s = Setup("Loans")
        var problem: String? = null
        var held: ResourcePoolAllocation? = null
        s.m.plan {
            actor("H", priority = 5) {
                val x = seize(s.a, queue = s.qa)
                held = x
                delay(5.0)
                release(x)
            }
            actor("P", priority = 1) {
                delay(1.0)
                val x = preempt(s.r1, queue = s.qa, rule = InterruptRule.RESUME)
                delay(2.0)
                release(x)
            }
            at(1.5) { problem = held!!.releaseIntoProblem(s.b) }
        }
        s.m.simulate(10.0)
        // the preemptor's allocation is another allocation of the member, so that rule is the first to fail
        assertTrue(problem!!.contains("other allocations"), problem)
    }

    @Test
    @DisplayName("A failure due at the release lands the member in the new pool failed")
    fun failureDueAtReleaseLandsFailed() {
        val s = Setup("FailedAtRelease")
        s.m.plan {
            actor("H") {
                val x = seize(s.a, queue = s.qa)
                delay(2.0)
                release(x, into = s.b)
                log.add("H@$time B has R1=${s.b.isMember(s.r1)} failed=${s.r1.isFailed}")
            }
            at(1.0) { s.r1.fail(InterruptRule.FINISH) }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("H@2.0 B has R1=true failed=true"), s.m.log)
    }

    @Test
    @DisplayName("Every member of a multi-member allocation moves")
    fun everyMemberMoves() {
        val s = Setup("Multi")
        s.m.plan {
            actor("H") {
                val x = seize(s.a, amountNeeded = 2, queue = s.qa)
                release(x, into = s.b)
                log.add("B=${s.b.resources.map { it.name }} A=${s.a.resources.map { it.name }}")
            }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("B=[R3, R1, R2] A=[]"), s.m.log)
    }
}

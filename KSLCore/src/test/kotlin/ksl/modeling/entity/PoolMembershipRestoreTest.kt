package ksl.modeling.entity

import ksl.modeling.entity.guiderules.RuleModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  Each replication starts from the members declared before the run, whatever moved in the previous one, and the
 *  declared members are restored at the end of each run. Pool A is declared with R1 and R2, pool B with R3.
 */
class PoolMembershipRestoreTest {

    private class Setup(name: String) {
        val m = RuleModel(name)
        val r1 = Resource(m, "R1")
        val r2 = Resource(m, "R2")
        val r3 = Resource(m, "R3")
        val a = ResourcePool(m, listOf(r1, r2), "A")
        val b = ResourcePool(m, listOf(r3), "B")
        val starts = mutableListOf<String>()

        fun record(tag: String) {
            starts.add("$tag A=${a.resources.map { it.name }} B=${b.resources.map { it.name }}")
        }
    }

    @Test
    @DisplayName("Every replication starts from the declared members, in the declared order")
    fun everyReplicationStartsFromTheDeclaredMembers() {
        val s = Setup("Restore")
        s.m.plan {
            at(0.0) { s.record("start") }
            // R1 goes to B and back, which leaves A's list as R2, R1; R2 then goes to B
            at(1.0) { s.a.transfer(s.r1, s.b) }
            at(2.0) { s.b.transfer(s.r1, s.a) }
            at(3.0) { s.a.transfer(s.r2, s.b); s.record("end") }
        }
        s.m.simulate(5.0, reps = 3)
        val start = "start A=[R1, R2] B=[R3]"
        val end = "end A=[R1] B=[R3, R2]"
        assertEquals(listOf(start, end, start, end, start, end), s.starts)
    }

    @Test
    @DisplayName("A resource in two pools is restored in both")
    fun resourceInTwoPoolsRestoredInBoth() {
        val s = Setup("TwoPools")
        val d = ResourcePool(s.m, listOf(s.r1), "D")
        val e = ResourcePool(s.m, listOf(Resource(s.m, "R5")), "E")
        val seen = mutableListOf<String>()
        s.m.plan {
            at(0.0) { seen.add("A=${s.a.isMember(s.r1)} D=${d.isMember(s.r1)} B=${s.b.isMember(s.r1)}") }
            at(1.0) { s.a.transfer(s.r1, s.b); d.transfer(s.r1, e) }
        }
        s.m.simulate(5.0, reps = 2)
        assertEquals(List(2) { "A=true D=true B=false" }, seen)
    }

    @Test
    @DisplayName("The aggregates start each replication at the restored members' sum, with no extra observations")
    fun aggregatesStartAtTheRestoredSum() {
        val s = Setup("Aggregates")
        val seen = mutableListOf<String>()
        s.m.plan {
            at(0.0) {
                val stat = s.a.numActiveUnits.withinReplicationStatistic
                seen.add("A active=${s.a.numActiveUnits.value} B active=${s.b.numActiveUnits.value} count=${stat.count}")
            }
            at(1.0) { s.a.transfer(s.r2, s.b) }
        }
        s.m.simulate(5.0, reps = 3)
        assertEquals(1, seen.distinct().size, seen.toString())
        assertTrue(seen.first().startsWith("A active=2.0 B active=1.0"), seen.first())
    }

    @Test
    @DisplayName("After a run that moved resources, adding and removing act on the declared members")
    fun betweenRunsTheDeclaredMembersAreChanged() {
        val s = Setup("BetweenRuns")
        var move = true
        s.m.plan { at(1.0) { if (move) s.a.transfer(s.r2, s.b) } }
        s.m.simulate(5.0)
        assertEquals(listOf("R1", "R2"), s.a.resources.map { it.name })
        assertEquals(listOf("R3"), s.b.resources.map { it.name })
        assertFalse(s.b.canRemoveResource(s.r2))
        assertTrue(s.a.canRemoveResource(s.r2))
        s.a.removeResource(s.r2)
        s.b.addResource(s.r2)
        s.starts.clear()
        move = false
        s.m.plan { at(0.0) { s.record("start") } }
        s.m.simulate(5.0)
        assertEquals("start A=[R1] B=[R3, R2]", s.starts.first())
    }

    @Test
    @DisplayName("A resource removed from the model between runs leaves the declared members")
    fun removedFromTheModelLeavesTheDeclaredMembers() {
        val s = Setup("Removed")
        s.m.plan { at(1.0) { s.a.transfer(s.r2, s.b) } }
        s.m.simulate(5.0)
        s.r2.removeFromModel()
        assertFalse(s.a.isInitialMember(s.r2))
        assertFalse(s.a.isMember(s.r2))
        assertFalse(s.b.isMember(s.r2))
    }
}

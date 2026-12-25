package ksl.modeling.entity

import ksl.modeling.entity.guiderules.RuleModel
import ksl.observers.ModelElementObserver
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 *  A depot holds resources in a number of spaces; processes take them and return them, waiting for a resource or
 *  for a space. Depot A has two spaces and starts with R1 and R2; depot B has one space and starts with R3.
 */
class ResourceDepotTest {

    private class Setup(name: String, aSpaces: Int = 2, bSpaces: Int = 1) {
        val m = RuleModel(name)
        val r1 = Resource(m, "R1")
        val r2 = Resource(m, "R2")
        val r3 = Resource(m, "R3")
        val a = ResourceDepot(m, aSpaces, listOf(r1, r2), "A")
        val b = ResourceDepot(m, bSpaces, listOf(r3), "B")

        fun counts(d: ResourceDepot) = "${d.name} at=${d.numAtDepotNow} free=${d.numFreeSpacesNow}"
    }

    @Test
    @DisplayName("A resource is taken and returned where it was taken, and the counts follow")
    fun takeAndReturnHere() {
        val s = Setup("TakeReturn")
        s.m.plan {
            actor("T") {
                val x = take(s.a)
                log.add("took ${x.allocations.single().myResource.name} ${s.counts(s.a)}")
                delay(2.0)
                returnTo(x, s.a)
                log.add("returned@$time ${s.counts(s.a)} released=${x.isReleased}")
            }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("took R1 A at=1 free=1", "returned@2.0 A at=2 free=0 released=true"), s.m.log)
    }

    @Test
    @DisplayName("A take waits for a resource, and a timed take times out on an empty depot")
    fun takeWaitsAndTimesOut() {
        val s = Setup("TakeWaits")
        s.m.plan {
            actor("H") { val x = take(s.b); delay(4.0); returnTo(x, s.b) }
            actor("W") { delay(1.0); val x = take(s.b); log.add("W took@$time"); returnTo(x, s.b) }
            actor("T") {
                delay(1.0)
                val r = takeOrTimeout(s.b, 1.0)
                log.add("T timedOut=${r.timedOut}@$time")
            }
        }
        s.m.simulate(10.0)
        assertEquals(listOf("T timedOut=true@2.0", "W took@4.0"), s.m.log)
    }

    @Test
    @DisplayName("A return waits for a space, and a timed return times out still holding the allocation")
    fun returnWaitsAndTimesOut() {
        val s = Setup("ReturnWaits")
        s.m.plan {
            // T takes R3 from B, and H fills B's one space with R1 from A
            actor("T") {
                val x = take(s.b)
                delay(1.0)
                val r = returnToOrTimeout(x, s.b, 1.0)
                log.add("T timedOut=${r.timedOut}@$time holds=${!x.isReleased}")
                returnTo(x, s.b)
                log.add("T returned@$time")
            }
            actor("H") {
                delay(0.5)
                val x = take(s.a)
                returnTo(x, s.b)
                log.add("H returned R1 to B@$time ${s.counts(s.b)}")
            }
            at(5.0) { s.b.transfer(s.r1, s.a) }
        }
        s.m.simulate(10.0)
        assertEquals(
            listOf("H returned R1 to B@0.5 B at=1 free=0", "T timedOut=true@2.0 holds=true", "T returned@5.0"),
            s.m.log
        )
    }

    @Test
    @DisplayName("A resource taken at one depot and returned to another leaves the first depot's count alone")
    fun returnElsewhereLeavesTheFirstCountAlone() {
        val s = Setup("Elsewhere", bSpaces = 2)
        val aCounts = mutableListOf<String>()
        s.a.addAtDepotChangeListener { aCounts.add("${it.numAtDepotNow}@${s.m.time}") }
        s.m.plan {
            actor("T") {
                delay(1.0)
                val x = take(s.a)
                delay(1.0)
                returnTo(x, s.b)
                log.add("A=${s.a.pool.resources.map { it.name }} B=${s.b.pool.resources.map { it.name }}")
            }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("1@1.0"), aCounts)
        assertEquals(listOf("A=[R2] B=[R3, R1]"), s.m.log)
    }

    @Test
    @DisplayName("A space freed by a take, and one freed by a transfer out, is served to a waiting returning entity")
    fun freedSpaceServesAWaitingReturn() {
        val s = Setup("FreedSpace")
        val other = ResourceDepot(s.m, 1, name = "Other")
        s.m.plan {
            // W takes R1 from A at 0 and waits to return it into B, which is full
            actor("W") { val x = take(s.a); returnTo(x, s.b); log.add("W returned@$time") }
            // V takes R2 and waits to return it into B too
            actor("V") { delay(0.1); val x = take(s.a); returnTo(x, s.b); log.add("V returned@$time") }
            // a take at B frees its space at 1; the transfer of R1 out of B frees it again at 2
            actor("T") { delay(1.0); val x = take(s.b); delay(10.0); returnTo(x, s.a) }
            at(2.0) { s.b.transfer(s.r1, other) }
        }
        s.m.simulate(20.0)
        assertEquals(listOf("W returned@1.0", "V returned@2.0"), s.m.log.take(2))
    }

    @Test
    @DisplayName("Two spaces freed in one event serve two returning entities, and a depot over its spaces serves none")
    fun spacesFreedInOneEventServeAsMany() {
        val s = Setup("KSpaces", aSpaces = 2, bSpaces = 2)
        val r4 = Resource(s.m, "R4")
        s.b.addResource(r4)
        val c = ResourceDepot(s.m, 3, listOf(Resource(s.m, "C1"), Resource(s.m, "C2"), Resource(s.m, "C3")), "C")
        val sink = ResourceDepot(s.m, 2, name = "Sink")
        s.m.plan {
            for (tag in listOf("W1", "W2", "W3")) {
                actor(tag) { val x = take(c); returnTo(x, s.b); log.add("$tag returned@$time") }
            }
            at(1.0) { s.b.transfer(s.r3, sink); s.b.transfer(r4, sink) }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("W1 returned@1.0", "W2 returned@1.0"), s.m.log)
    }

    @Test
    @DisplayName("A space reserved for a waiting returning entity is not taken by a newcomer at the same instant")
    fun reservedSpaceIsNotTakenByANewcomer() {
        val s = Setup("Reserved")
        val other = ResourceDepot(s.m, 2, name = "Other")
        s.m.plan {
            actor("W") { val x = take(s.a); returnTo(x, s.b); log.add("W returned@$time") }
            at(1.0) { s.b.transfer(s.r3, other) }
            // N arrives in the same instant, after the space was reserved for W
            actor("N") {
                delay(1.0)
                val x = take(s.a)
                log.add("N free=${s.b.hasFreeSpace()}")
                returnTo(x, s.b)
                log.add("N returned@$time")
            }
            at(3.0) { s.b.transfer(s.r1, other) }
        }
        s.m.simulate(10.0)
        assertEquals(listOf("W returned@1.0", "N free=false", "N returned@3.0"), s.m.log)
    }

    @Test
    @DisplayName("A returning entity whose wait times out is passed over, and the next returning entity is served")
    fun timedOutReturnIsPassedOver() {
        val s = Setup("PassedOver")
        val other = ResourceDepot(s.m, 2, name = "Other")
        s.m.plan {
            actor("W1") {
                val x = take(s.a)
                val r = returnToOrTimeout(x, s.b, 2.0, timeoutPriority = 1)
                log.add("W1 timedOut=${r.timedOut}")
                returnTo(x, s.a)
            }
            actor("W2") { delay(0.1); val x = take(s.a); returnTo(x, s.b); log.add("W2 returned@$time") }
            at(2.0) { s.b.transfer(s.r3, other) }
        }
        s.m.simulate(10.0)
        assertEquals(listOf("W1 timedOut=true", "W2 returned@2.0"), s.m.log)
    }

    @Test
    @DisplayName("A returning entity terminated while waiting, or after its space was reserved, gives the space to the next")
    fun terminatedReturnGivesTheSpaceOn() {
        for (afterReservation in listOf(false, true)) {
            val s = Setup("Terminated$afterReservation")
            val other = ResourceDepot(s.m, 2, name = "Other")
            var w1: ProcessModel.Entity? = null
            s.m.plan {
                w1 = actor("W1") { val x = take(s.a); returnTo(x, s.b); log.add("W1 returned@$time") }
                actor("W2") { delay(0.1); val x = take(s.a); returnTo(x, s.b); log.add("W2 returned@$time") }
                if (!afterReservation) at(1.0) { w1!!.terminateProcess() }
                at(2.0) {
                    s.b.transfer(s.r3, other)
                    if (afterReservation) w1!!.terminateProcess()
                }
            }
            s.m.simulate(10.0)
            assertEquals(listOf("W2 returned@2.0"), s.m.log, "after reservation $afterReservation")
            assertEquals(0, s.b.numReservedSpaces)
        }
    }

    @Test
    @DisplayName("Every process release of a take is refused when its depot has no space")
    fun everyReleasePathIsRefusedWithNoSpace() {
        val paths = listOf("pool", "member", "resource", "all")
        for (path in paths) {
            val s = Setup("NoSpace$path", aSpaces = 2, bSpaces = 1)
            val c = ResourceDepot(s.m, 1, name = "C")
            s.m.plan {
                actor("T") {
                    val x = take(s.b)
                    // fill B's freed space with R1 from A
                    val y = take(s.a)
                    returnTo(y, s.b)
                    val e = assertThrows<IllegalArgumentException> {
                        when (path) {
                            "pool" -> release(x)
                            "member" -> release(x.allocations.single())
                            "resource" -> release(s.r3)
                            else -> releaseAllResources()
                        }
                    }
                    log.add(if (e.message!!.contains("free spaces")) "refused" else e.message!!)
                    log.add("can=${s.b.canReleaseHere(x)}")
                    returnTo(x, c)
                }
            }
            s.m.simulate(5.0)
            assertEquals(listOf("refused", "can=false"), s.m.log, path)
        }
    }

    @Test
    @DisplayName("A terminated taker's resource is returned over the spaces, and the depot counts it so")
    fun terminatedTakerReturnsOverTheSpaces() {
        val s = Setup("OverSpaces", aSpaces = 2, bSpaces = 1)
        var t: ProcessModel.Entity? = null
        s.m.plan {
            t = actor("T") { val x = take(s.b); delay(10.0); returnTo(x, s.b) }
            actor("F") { delay(0.5); val y = take(s.a); returnTo(y, s.b) }
            at(1.0) {
                t!!.terminateProcess()
                log.add("${s.counts(s.b)} members=${s.b.pool.resources.size}")
            }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("B at=2 free=0 members=2"), s.m.log)
        assertEquals(2.0, s.b.numAtDepot.withinReplicationStatistic.max, 0.0)
    }

    @Test
    @DisplayName("A depot's member cannot be seized directly, by seize, a timed seize, a seize trigger or preempt")
    fun directSeizesAreRefused() {
        val ways = listOf("seize", "timed", "trigger", "preempt")
        for (way in ways) {
            val s = Setup("Direct$way")
            val q = RequestQ(s.m, "Q")
            s.m.plan {
                actor("D") {
                    val e = assertThrows<IllegalArgumentException> {
                        when (way) {
                            "seize" -> seize(s.r1, queue = q)
                            "timed" -> seizeOrTimeout(s.r1, timeout = 1.0, queue = q)
                            "trigger" -> waitForFirst(s.r1.seizeTrigger(queue = q))
                            else -> preempt(s.r1, queue = q)
                        }
                    }
                    log.add(if (e.message!!.contains("depot A")) "refused" else e.message!!)
                }
            }
            s.m.simulate(5.0)
            assertEquals(listOf("refused"), s.m.log, way)
        }
    }

    @Test
    @DisplayName("A resource in another pool, or at another depot, is refused by a depot, and a depot's member by a pool")
    fun membersBelongToOneDepot() {
        val s = Setup("OneDepot")
        val loose = Resource(s.m, "Loose")
        ResourcePool(s.m, listOf(loose), "P")
        assertFalse(s.a.canAddResource(loose))
        assertTrue(s.a.addResourceProblem(loose)!!.contains("pool P"))
        assertFalse(s.a.canAddResource(s.r3))
        assertThrows<IllegalArgumentException> { ResourcePool(s.m, listOf(s.r1), "Q") }
        assertSame(s.a, s.r1.depot)
    }

    @Test
    @DisplayName("A member whose capacity rises is still taken whole, also when two takes are served in one offer")
    fun memberIsTakenWhole() {
        val s = Setup("Whole", aSpaces = 2, bSpaces = 1)
        s.m.plan {
            at(0.0) { s.r1.changeCapacity(s.r1.CapacityChangeNotice(2)) }
            actor("T1") { delay(0.5); val x = take(s.a); log.add("T1 ${x.allocations.single().myResource.name}"); delay(5.0); returnTo(x, s.a) }
            actor("T2") { delay(0.6); val x = take(s.a); log.add("T2 ${x.allocations.single().myResource.name}"); delay(5.0); returnTo(x, s.a) }
            actor("T3") { delay(0.7); val x = take(s.a); log.add("T3 ${x.allocations.single().myResource.name}@$time"); returnTo(x, s.a) }
        }
        s.m.simulate(10.0)
        assertEquals(listOf("T1 R1", "T2 R2", "T3 R1@5.5"), s.m.log)
    }

    @Test
    @DisplayName("Two takes waiting are served in one offer, each with its own resource")
    fun twoTakesInOneOffer() {
        val s = Setup("TwoTakes", aSpaces = 2, bSpaces = 2)
        val c = ResourceDepot(s.m, 2, name = "C")
        s.m.plan {
            actor("T1") { val x = take(c); log.add("T1 ${x.allocations.single().myResource.name}@$time"); returnTo(x, c) }
            actor("T2") { val x = take(c); log.add("T2 ${x.allocations.single().myResource.name}@$time"); returnTo(x, c) }
            actor("M") {
                val x = take(s.a, takeRule = null)
                val y = take(s.a)
                release(x, into = c.myPool)
                release(y, into = c.myPool)
            }
        }
        s.m.simulate(5.0)
        assertEquals(setOf("T1 R1@0.0", "T2 R2@0.0"), s.m.log.toSet())
    }

    @Test
    @DisplayName("The restore between replications changes no count, tells no listener, and leaves each resource's depot right")
    fun restoreBetweenReplications() {
        val s = Setup("RestoreDepot", bSpaces = 2)
        val told = mutableListOf<Double>()
        val starts = mutableListOf<String>()
        s.a.addAtDepotChangeListener { told.add(s.m.time) }
        s.m.plan {
            at(0.0) { starts.add("${s.counts(s.a)} ${s.counts(s.b)} r1=${s.r1.depot?.name}") }
            at(1.0) { s.a.transfer(s.r1, s.b) }
        }
        s.m.simulate(5.0, reps = 2)
        assertEquals(List(2) { "A at=2 free=0 B at=1 free=1 r1=A" }, starts)
        assertEquals(listOf(1.0, 1.0), told)
    }

    @Test
    @DisplayName("A depot may start empty, and a failed member at the depot holds a space and is not taken")
    fun emptyStartAndFailedMember() {
        val s = Setup("EmptyFailed")
        val empty = ResourceDepot(s.m, 1, name = "Empty")
        s.m.plan {
            at(0.0) {
                log.add("empty has=${empty.hasResource()} free=${empty.hasFreeSpace()}")
                s.r1.fail()
            }
            actor("T") { delay(1.0); val x = take(s.a); log.add("took ${x.allocations.single().myResource.name} ${s.counts(s.a)}"); returnTo(x, s.a) }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("empty has=false free=true", "took R2 A at=1 free=1"), s.m.log)
    }

    @Test
    @DisplayName("A taken resource is not transferred out: it is not settled, and moves by being returned elsewhere")
    fun takenResourceIsNotTransferred() {
        val s = Setup("TakenOut", bSpaces = 2)
        s.m.plan {
            actor("T") {
                val x = take(s.a)
                log.add(s.a.transferProblem(s.r1, s.b)!!)
                returnTo(x, s.a)
            }
        }
        s.m.simulate(5.0)
        assertTrue(s.m.log.single().contains("not settled"), s.m.log.single())
    }

    @Test
    @DisplayName("A depot whose starting resources do not fit its spaces refuses to start")
    fun stockMustFit() {
        val m = RuleModel("Stock")
        ResourceDepot(m, 1, listOf(Resource(m, "X1"), Resource(m, "X2")), "D")
        val e = assertThrows<IllegalArgumentException> { m.simulate(1.0) }
        assertTrue(e.message!!.contains("2 resources") && e.message!!.contains("1 spaces"), e.message)
    }

    @Test
    @DisplayName("The at-depot and free-space statistics match a hand-computed sample path")
    fun statisticsMatchAHandComputation() {
        val s = Setup("Stats", aSpaces = 3)
        s.m.plan {
            // A: 2 at the depot from 0 to 2, 1 from 2 to 6, 2 from 6 to 10; free = 3 - at
            actor("T") { delay(2.0); val x = take(s.a); delay(4.0); returnTo(x, s.a) }
        }
        s.m.simulate(10.0)
        val at = (2.0 * 2 + 1.0 * 4 + 2.0 * 4) / 10.0
        assertEquals(at, s.a.numAtDepot.acrossReplicationStatistic.average, 1.0e-12)
        assertEquals(3.0 - at, s.a.numFreeSpaces.acrossReplicationStatistic.average, 1.0e-12)
    }

    @Test
    @DisplayName("The change listener is told after every change of the number at the depot")
    fun changeListenerIsTold() {
        val s = Setup("Listener")
        val seen = mutableListOf<String>()
        s.a.addAtDepotChangeListener { seen.add("${it.numAtDepotNow}@${s.m.time}") }
        s.m.plan {
            actor("T") { delay(1.0); val x = take(s.a); delay(1.0); returnTo(x, s.a) }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("1@1.0", "2@2.0"), seen)
    }

    @Test
    @DisplayName("A resource with a request for itself waiting is not returned into a depot, where the request would take it")
    fun directRequestKeepsAResourceOutOfADepot() {
        val m = RuleModel("DirectWaiting")
        val r = Resource(m, "R")
        val p = ResourcePool(m, listOf(r), "P")
        val q = RequestQ(m, "Q")
        val pq = RequestQ(m, "PQ")
        val d = ResourceDepot(m, 1, name = "D")
        m.plan {
            actor("E1") {
                val a = seize(p, queue = pq)
                delay(2.0)
                log.add("canReturn=${d.canReturnTo(a)} ${d.returnProblem(a)!!.contains("request for the resource itself")}")
                release(a)
            }
            actor("E2") { delay(1.0); val a = seize(r, queue = q); log.add("E2 served@$time"); release(a) }
        }
        m.simulate(5.0)
        assertEquals(listOf("canReturn=false true", "E2 served@2.0"), m.log)
    }

    @Test
    @DisplayName("A depot's change listener sees a transferred resource already in the pool it joined")
    fun listenerSeesTheWholeMove() {
        val s = Setup("WholeMove")
        val p = ResourcePool(s.m, listOf(Resource(s.m, "P1")), "P")
        val seen = mutableListOf<String>()
        s.a.addAtDepotChangeListener { seen.add("inP=${p.isMember(s.r1)} inA=${s.a.pool.resources.contains(s.r1)}") }
        s.m.plan { at(1.0) { s.a.transfer(s.r1, p) } }
        s.m.simulate(5.0)
        assertEquals(listOf("inP=true inA=false"), seen)
    }

    @Test
    @DisplayName("A terminated taker's resource returned over the spaces while a space is reserved breaks no invariant")
    fun overSpacesWithAReservationIsNotABreak() {
        val was = ResourceInvariants.enabled
        ResourceInvariants.enabled = true
        try {
            val m = RuleModel("OverReserved")
            val r1 = Resource(m, "R1")
            val r2 = Resource(m, "R2")
            val r3 = Resource(m, "R3")
            val r4 = Resource(m, "R4")
            val d = ResourceDepot(m, 2, listOf(r1, r2), "D")
            val e = ResourceDepot(m, 2, listOf(r3, r4), "E")
            var x: ProcessModel.Entity? = null
            m.plan {
                x = actor("X") { take(d); delay(100.0) }
                actor("Z") { delay(0.1); val a = take(e); returnTo(a, d) }
                actor("W") { delay(0.2); val a = take(e); returnTo(a, d); log.add("W returned@$time") }
                actor("T") {
                    delay(1.0)
                    val a = take(d)
                    x!!.terminateProcess()
                    log.add("${d.numAtDepotNow} at, ${d.numReservedSpaces} reserved")
                    delay(10.0)
                    returnTo(a, e)
                }
            }
            m.simulate(5.0)
            assertEquals(listOf("2 at, 1 reserved", "W returned@1.0"), m.log)
        } finally {
            ResourceInvariants.enabled = was
        }
    }

    @Test
    @DisplayName("After a run the depot counts the declared members it starts each replication with")
    fun countsAfterTheRunMatchTheMembers() {
        val s = Setup("AfterRun", bSpaces = 2)
        s.m.plan { at(1.0) { s.a.transfer(s.r1, s.b) } }
        s.m.simulate(5.0)
        assertEquals(listOf("R1", "R2"), s.a.atDepot.map { it.name })
        assertEquals(2, s.a.numAtDepotNow)
        assertEquals(listOf("R3"), s.b.atDepot.map { it.name })
    }

    @Test
    @DisplayName("A return refused when its space comes passes the space to the next returning entity")
    fun refusedReturnPassesTheSpaceOn() {
        val m = RuleModel("RefusedReturn")
        val mm = Resource(m, "M")
        val p = ResourcePool(m, listOf(mm), "P")
        val q = RequestQ(m, "Q")
        val zq = RequestQ(m, "ZQ")
        val r1 = Resource(m, "R1")
        val d = ResourceDepot(m, 1, listOf(r1), "D")
        val e2 = ResourceDepot(m, 1, listOf(Resource(m, "R3")), "E")
        m.plan {
            actor("E") {
                val a = seize(p, queue = q)
                delay(1.0)
                var refused: Throwable? = null
                try { returnTo(a, d) } catch (t: IllegalArgumentException) { refused = t }
                log.add("E refused@$time ${refused != null}")
                release(a)
            }
            actor("Z") { delay(1.5); val a = preempt(mm, queue = zq, rule = InterruptRule.FINISH); release(a) }
            actor("W") { delay(1.6); val a = take(e2); returnTo(a, d); log.add("W returned@$time") }
            actor("X") { delay(2.0); val a = take(d); delay(10.0); returnTo(a, e2) }
        }
        m.simulate(20.0)
        assertEquals(listOf("E refused@2.0 true", "W returned@2.0"), m.log)
    }

    @Test
    @DisplayName("Both depots' listeners see a transfer between them complete")
    fun bothListenersSeeTheMoveComplete() {
        val s = Setup("BothListeners", bSpaces = 2)
        val seen = mutableListOf<String>()
        s.a.addAtDepotChangeListener { seen.add("A tells: A=${s.a.numAtDepotNow} B=${s.b.numAtDepotNow}") }
        s.b.addAtDepotChangeListener { seen.add("B tells: A=${s.a.numAtDepotNow} B=${s.b.numAtDepotNow}") }
        s.m.plan { at(1.0) { s.a.transfer(s.r1, s.b) } }
        s.m.simulate(5.0)
        assertEquals(listOf("A tells: A=1 B=2", "B tells: A=1 B=2"), seen)
    }

    @Test
    @DisplayName("An entity in a queue of its own is refused by returnTo even when a space is free")
    fun queuedEntityIsRefusedEveryTime() {
        val s = Setup("Queued", bSpaces = 2)
        val own = ksl.modeling.queue.Queue<ProcessModel.Entity>(s.m, "Own")
        s.m.plan {
            actor("H") {
                val a = take(s.a)
                own.enqueue(entity)
                var refused = false
                try { returnTo(a, s.b) } catch (t: IllegalStateException) { refused = true }
                log.add("free=${s.b.numFreeSpacesNow} refused=$refused")
                own.remove(entity)
                returnTo(a, s.b)
                log.add("returned@$time")
            }
        }
        s.m.simulate(5.0)
        assertEquals(listOf("free=1 refused=true", "returned@0.0"), s.m.log)
    }

    /** The log of a model in which R3 waits for a space at the full depot A, which a take frees at time 1. */
    private fun returnServedByATake(): List<String> {
        val s = Setup("Inner", aSpaces = 2)
        s.a.addAtDepotChangeListener { s.m.log.add("told ${s.counts(s.a)}") }
        s.m.plan {
            actor("Returner") { val x = take(s.b); returnTo(x, s.a); log.add("returned@$time") }
            actor("Taker") { delay(1.0); val x = take(s.a); delay(5.0); returnTo(x, s.b) }
        }
        return s.m.simulate(10.0).log.toList()
    }

    @Test
    @DisplayName("A model with depots is unaffected by another model's transfer in progress, as when they run on two threads")
    fun modelsWithDepotsShareNothing() {
        val alone = returnServedByATake()
        assertTrue("returned@1.0" in alone, "$alone")
        val s = Setup("Outer", bSpaces = 2)
        var duringTransfer: List<String>? = null
        var transferring = false
        // told as the count changes, part way through the transfer
        (s.a.numAtDepot as ModelElement).attachModelElementObserver(object : ModelElementObserver() {
            override fun update(modelElement: ModelElement) {
                if (transferring && duringTransfer == null) duringTransfer = returnServedByATake()
            }
        })
        s.m.plan {
            at(1.0) {
                transferring = true
                s.a.transfer(s.r1, s.b)
                transferring = false
            }
        }
        s.m.simulate(5.0)
        assertEquals(alone, duringTransfer)
    }
}

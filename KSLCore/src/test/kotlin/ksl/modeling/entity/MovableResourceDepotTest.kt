package ksl.modeling.entity

import ksl.modeling.entity.guiderules.RuleModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.MovableResourceDepot
import ksl.modeling.spatial.MovableResourcePool
import ksl.modeling.spatial.MovableResourcePoolWithQ
import ksl.modeling.spatial.MovePurpose
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 *  Movable pools transfer members and take releases into them, and a located depot holds movable resources at its
 *  location. On a plane, station North is at (0, 10) and South at (0, 0), 10 apart. Depot N at North has two spaces
 *  and starts with V1 and V2, velocity 1; depot S at South has one space and starts with V3, velocity 2. Pool P is an
 *  ordinary movable pool at South with W1, velocity 5.
 */
class MovableResourceDepotTest {

    private class Setup(name: String, nSpaces: Int = 2, sSpaces: Int = 1) {
        val m = RuleModel(name)
        val plane = Euclidean2DPlane().also { m.model.spatialModel = it }
        val north = plane.Point(0.0, 10.0, "North")
        val south = plane.Point(0.0, 0.0, "South")
        val v1 = MovableResource(m, north, ConstantRV(1.0), "V1")
        val v2 = MovableResource(m, north, ConstantRV(1.0), "V2")
        val v3 = MovableResource(m, south, ConstantRV(1.0), "V3")
        val w1 = MovableResource(m, south, ConstantRV(1.0), "W1")
        val n = MovableResourceDepot(m, north, nSpaces, ConstantRV(1.0), listOf(v1, v2), "N")
        val s = MovableResourceDepot(m, south, sSpaces, ConstantRV(2.0), listOf(v3), "S")
        val p = MovableResourcePool(m, listOf(w1), ConstantRV(5.0), "P")

        fun counts(d: MovableResourceDepot) = "${d.name} at=${d.numAtDepotNow} free=${d.numFreeSpacesNow}"
    }

    @Test
    @DisplayName("A resource is taken, moved to another depot's location and returned there, taking that depot's velocity")
    fun takeMoveReturnElsewhere() {
        val x = Setup("Relocate", sSpaces = 2)
        x.m.plan {
            actor("T") {
                val a = take(x.n)
                log.add("took ${a.myResource.name} ${x.counts(x.n)}")
                move(x.v1, x.south)
                log.add("arrived@$time")
                returnTo(a, x.s)
                log.add("${x.counts(x.s)} member=${x.s.pool.resourcesByName.containsKey("V1")} depot=${x.v1.depot?.name} velocity=${x.v1.velocity.value}")
                val b = take(x.s, takeRule = null)
                log.add("took ${b.myResource.name}")
                returnTo(b, x.s)
            }
        }
        x.m.simulate(30.0)
        assertEquals(
            listOf("took V1 N at=1 free=1", "arrived@10.0", "S at=2 free=0 member=true depot=S velocity=2.0", "took V3"),
            x.m.log
        )
    }

    @Test
    @DisplayName("A return away from the depot's location is refused, and so is every release of a take there")
    fun returnAndReleaseAwayFromTheDepotAreRefused() {
        val x = Setup("Away")
        x.m.plan {
            actor("T") {
                val a = take(x.n)
                move(x.v1, x.south)
                log.add("canReturn=${x.n.canReturnTo(a)} canReleaseHere=${x.n.canReleaseHere(a)}")
                val e1 = assertThrows<IllegalArgumentException> { returnTo(a, x.n) }
                log.add(if (e1.message!!.contains("move it there first")) "return refused" else e1.message!!)
                val e2 = assertThrows<IllegalArgumentException> { release(a) }
                log.add(if (e2.message!!.contains("not at depot N's location")) "release refused" else e2.message!!)
                move(x.v1, x.north)
                returnTo(a, x.n)
                log.add("returned ${x.counts(x.n)}")
            }
        }
        x.m.simulate(30.0)
        assertEquals(listOf("canReturn=false canReleaseHere=false", "return refused", "release refused", "returned N at=2 free=0"), x.m.log)
    }

    @Test
    @DisplayName("A depot's member is not moved, driven or sent home unless the moving entity holds it")
    fun membersMoveOnlyWhileHeld() {
        val x = Setup("Held")
        x.m.plan {
            actor("M") {
                val e1 = assertThrows<IllegalArgumentException> { move(x.v1, x.south) }
                log.add(if (e1.message!!.contains("take it from the depot first")) "move refused" else e1.message!!)
                val e2 = assertThrows<IllegalArgumentException> { driveTo(x.v1, x.south) }
                log.add(if (e2.message!!.contains("take it from the depot first")) "drive refused" else e2.message!!)
            }
            at(1.0) {
                val e3 = assertThrows<IllegalArgumentException> { x.v2.sendToHomeBase() }
                log.add(if (e3.message!!.contains("belongs to depot N")) "home refused" else e3.message!!)
            }
        }
        x.m.simulate(5.0)
        assertEquals(listOf("move refused", "drive refused", "home refused"), x.m.log)
    }

    @Test
    @DisplayName("A movable depot's stock must start at its location, and an added resource must have that initial location")
    fun stockStartsAtTheLocation() {
        val x = Setup("Stock")
        val stray = MovableResource(x.m, x.south, ConstantRV(1.0), "Stray")
        assertFalse(x.n.canAddResource(stray))
        assertTrue(x.n.addResourceProblem(stray)!!.contains("initial location South"))
        assertFalse(x.n.canAddResource(x.w1))
        val here = MovableResource(x.m, x.north, ConstantRV(1.0), "Here")
        val e = assertThrows<IllegalArgumentException> { x.n.addResource(here); x.m.simulate(1.0) }
        assertTrue(e.message!!.contains("3 resources") && e.message!!.contains("2 spaces"), e.message)
    }

    @Test
    @DisplayName("A movable resource transfers between pools, with the location, membership and velocity rules")
    fun movableTransfer() {
        val x = Setup("Transfer", sSpaces = 2)
        val q = MovableResourcePool(x.m, listOf(MovableResource(x.m, x.south, ConstantRV(1.0), "Q1")), ConstantRV(7.0), "Q")
        val seen = mutableListOf<String>()
        x.m.plan {
            at(1.0) {
                seen.add("toQ=${x.p.transferProblem(x.w1, q)}")
                x.p.transfer(x.w1, q)
                seen.add("w1 velocity=${x.w1.velocity.value} inQ=${q.resourcesByName.containsKey("W1")}")
                seen.add("intoS=${x.n.transferProblem(x.v1, x.s)!!.contains("not at depot S's location")}")
                seen.add("toP=${x.s.canTransfer(x.v3, x.p)}")
                x.s.transfer(x.v3, x.p)
                seen.add("v3 depot=${x.v3.depot} velocity=${x.v3.velocity.value} ${x.counts(x.s)}")
            }
        }
        x.m.simulate(5.0, reps = 2)
        val one = listOf("toQ=null", "w1 velocity=7.0 inQ=true", "intoS=true", "toP=true", "v3 depot=null velocity=5.0 S at=0 free=2")
        assertEquals(one + one, seen)
    }

    @Test
    @DisplayName("A busy movable resource is not transferred, and is released into another pool, taking its velocity")
    fun busyMovesByReleaseInto() {
        val x = Setup("ReleaseInto")
        val q = MovableResourcePool(x.m, listOf(MovableResource(x.m, x.south, ConstantRV(1.0), "Q1")), ConstantRV(7.0), "Q")
        val pq = RequestQ(x.m, "PQ")
        x.m.plan {
            actor("U") {
                val a = seize(x.p, pq)
                log.add("transfer refused=${x.p.transferProblem(x.w1, q)!!.contains("not settled")}")
                log.add("canInto=${a.canReleaseInto(q)} own=${a.canReleaseInto(x.p)}")
                release(a, into = q)
                log.add("inQ=${q.isMember(x.w1)} inP=${x.p.isMember(x.w1)} velocity=${x.w1.velocity.value} busy=${x.w1.numBusy}")
            }
        }
        x.m.simulate(5.0)
        assertEquals(listOf("transfer refused=true", "canInto=true own=true", "inQ=true inP=false velocity=7.0 busy=0"), x.m.log)
        assertSame(null, x.w1.depot)
    }

    @Test
    @DisplayName("A movable resource seized from a pool is returned into a located depot and takes its velocity")
    fun returnFromAPoolIntoADepot() {
        val x = Setup("PoolToDepot", sSpaces = 2)
        val pq = RequestQ(x.m, "PQ")
        x.m.plan {
            actor("U") {
                val a = seize(x.p, pq)
                log.add("can=${x.s.canReturnTo(a)}")
                returnTo(a, x.s)
                log.add("${x.counts(x.s)} inP=${x.p.isMember(x.w1)} depot=${x.w1.depot?.name} velocity=${x.w1.velocity.value}")
            }
        }
        x.m.simulate(5.0)
        assertEquals(listOf("can=true", "S at=2 free=0 inP=false depot=S velocity=2.0"), x.m.log)
    }

    @Test
    @DisplayName("A taker terminated away from the depot leaves its resource in no pool; at the depot, it is returned")
    fun terminatedTaker() {
        for (away in listOf(true, false)) {
            val x = Setup("Terminated$away")
            var t: ProcessModel.Entity? = null
            x.m.plan {
                t = actor("T") {
                    take(x.n)
                    if (away) move(x.v1, x.south)
                    delay(100.0)
                }
                at(20.0) {
                    t!!.terminateProcess()
                    log.add("member=${x.n.pool.resourcesByName.containsKey("V1")} depot=${x.v1.depot?.name} ${x.counts(x.n)}")
                }
            }
            x.m.simulate(30.0)
            val expected = if (away) "member=false depot=null N at=1 free=1" else "member=true depot=N N at=2 free=0"
            assertEquals(listOf(expected), x.m.log, "away $away")
        }
    }

    @Test
    @DisplayName("Each replication starts from the declared members, velocities and depots")
    fun restoreBetweenReplications() {
        val y = Setup("Restore", sSpaces = 2)
        val r = MovableResourcePool(y.m, listOf(MovableResource(y.m, y.south, ConstantRV(1.0), "R1")), ConstantRV(9.0), "R")
        val starts = mutableListOf<String>()
        y.m.plan {
            at(0.0) { starts.add("${y.counts(y.n)} ${y.counts(y.s)} v1=${y.v1.depot?.name} w1=${y.w1.velocity.value} p=${y.p.resources.size}") }
            actor("T") { val a = take(y.n); move(y.v1, y.south); returnTo(a, y.s) }
            at(1.0) { y.p.transfer(y.w1, r) }
        }
        y.m.simulate(30.0, reps = 2)
        assertEquals(List(2) { "N at=2 free=0 S at=1 free=1 v1=N w1=5.0 p=1" }, starts)
    }


    @Test
    @DisplayName("A member declared after its depot and left away at a replication's end starts the next at the depot")
    fun memberDeclaredAfterTheDepot() {
        val m = RuleModel("DeclaredAfter")
        val plane = Euclidean2DPlane().also { m.model.spatialModel = it }
        val north = plane.Point(0.0, 10.0, "North")
        val south = plane.Point(0.0, 0.0, "South")
        val d = MovableResourceDepot(m, north, 1, ConstantRV(1.0), name = "N")
        val late = MovableResource(m, north, ConstantRV(1.0), "Late")
        d.addResource(late)
        val starts = mutableListOf<String>()
        m.plan {
            at(0.0) { starts.add("at=${d.numAtDepotNow}") }
            actor("T") { val a = take(d); move(late, south); delay(100.0); move(late, north); returnTo(a, d) }
        }
        m.simulate(20.0, reps = 2)
        assertEquals(listOf("at=1", "at=1"), starts)
    }

    @Test
    @DisplayName("A vehicle whose driver is terminated on the way stops there and is not back at the depot")
    fun terminatedDriver() {
        val x = Setup("TerminatedDriver")
        fun state() = "${x.counts(x.n)} member=${x.n.pool.resourcesByName.containsKey("V1")} " +
            "travelling=${x.v1.isTravelling} moving=${x.v1.isMoving} y=${x.v1.positionNow.y} went=${x.v1.distanceTravelled}"
        x.m.plan {
            val t = actor("T") { take(x.n); driveTo(x.v1, x.south) }
            at(5.0) { t.terminateProcess() }
            at(5.5) { log.add(state()) }
            at(12.0) { log.add(state()) }
        }
        x.m.simulate(30.0)
        assertEquals(List(2) { "N at=1 free=1 member=false travelling=false moving=false y=5.0 went=5.0" }, x.m.log)
    }

    @Test
    @DisplayName("A pool's vehicle whose driver is terminated on the way stops before the next request gets it")
    fun terminatedDriverOfAPoolVehicle() {
        val x = Setup("TerminatedPoolDriver")
        val pool = MovableResourcePoolWithQ(x.m, listOf(MovableResource(x.m, x.south, ConstantRV(1.0), "Q1")), ConstantRV(1.0), name = "Q")
        val q1 = pool.resources.first() as MovableResource
        x.m.plan {
            val t = actor("T") { seize(pool); driveTo(q1, x.north) }
            at(4.0) { t.terminateProcess() }
            actor("Next") {
                delay(1.0)
                val a = seize(pool)
                log.add("got it@$time y=${q1.currentLocation.y} travelling=${q1.isTravelling}")
                delay(10.0)
                log.add("y=${q1.currentLocation.y}")
                release(a)
            }
        }
        x.m.simulate(30.0)
        assertEquals(listOf("got it@4.0 y=4.0 travelling=false", "y=4.0"), x.m.log)
    }

    @Test
    @DisplayName("A vehicle that is travelling is not returned; halted at the depot, or brought back there, it is")
    fun aVehicleOnItsWayIsNotReturned() {
        val x = Setup("OnItsWay")
        x.m.plan {
            actor("T") {
                val a = take(x.n)
                x.v1.beginTravelTo(x.south, MovePurpose.SERVICE, it)
                log.add("travelling ${x.n.canReturnTo(a)} ${x.n.canReleaseHere(a)}")
                delay(4.0)
                x.v1.halt()
                log.add("halted away ${x.n.canReturnTo(a)} ${x.n.canReleaseHere(a)}")
                move(x.v1, x.north)
                log.add("back ${x.n.canReturnTo(a)} ${x.n.canReleaseHere(a)}")
                returnTo(a, x.n)
                log.add("${x.counts(x.n)} travelling=${x.v1.isTravelling} halted=${x.v1.isHalted} y=${x.v1.positionNow.y}")
            }
        }
        x.m.simulate(30.0)
        assertEquals(listOf("travelling false false", "halted away false false", "back true true", "N at=2 free=0 travelling=false halted=false y=10.0"), x.m.log)
    }

    @Test
    @DisplayName("A vehicle driven by a process its holder called stops when either of the two is terminated")
    fun terminatedWithACalledDriver() {
        for (terminateCaller in listOf(true, false)) {
            val x = Setup("CalledDriver$terminateCaller")
            val q1 = MovableResource(x.m, x.south, ConstantRV(1.0), "Q1")
            val pool = MovableResourcePoolWithQ(x.m, listOf(q1), ConstantRV(1.0), name = "Q")
            x.m.plan {
                val driver = Actor("Driver", 5) { driveTo(q1, x.north) }
                val holder = actor("Holder") { seize(pool); waitFor(driver.script) }
                at(4.0) { (if (terminateCaller) holder else driver).terminateProcess() }
                at(6.0) { log.add("busy=${q1.numBusy} travelling=${q1.isTravelling} y=${q1.currentLocation.y}") }
            }
            x.m.simulate(30.0)
            assertEquals(listOf("busy=0 travelling=false y=4.0"), x.m.log, "caller terminated: $terminateCaller")
        }
    }
}

package ksl.modeling.entity

import ksl.modeling.entity.guiderules.RuleModel
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Free units are offered when they are freed; `reofferFreeUnits()` offers them again after a change to what a
 * selection rule reads. A one-unit pool member, a cart, sits idle at location 2; R asks at 1 for a cart at
 * location 1, and the cart is moved there, idle, at 3.
 */
class PoolReofferTest {

    private class Cart(parent: ModelElement, name: String) : Resource(parent, name, capacity = 1) {
        var location = 2
        override fun initialize() {
            super.initialize()
            location = 2
        }
    }

    private class At(private val location: Int) : ResourceSelectionRuleIfc {
        override fun selectResources(amountNeeded: Int, list: List<Resource>): MutableList<Resource> {
            val here = list.filter { (it as Cart).location == location && it.numAvailableUnits >= 1 }
            return if (here.size >= amountNeeded) here.take(amountNeeded).toMutableList() else mutableListOf()
        }
    }

    private fun moved(move: Boolean, reoffer: Boolean): RuleModel {
        val m = RuleModel("Reoffer$move$reoffer")
        val cart = Cart(m, "Cart")
        val pool = ResourcePool(m, listOf(cart), "Pool")
        val q = RequestQ(m, "AtLocation1Q")
        m.plan {
            actor("R") {
                delay(1.0)
                val a = seize(pool, queue = q, resourceSelectionRule = At(1))
                log.add("R served@$time")
                delay(1.0)
                release(a)
            }
            at(3.0) {
                if (move) cart.location = 1
                if (reoffer) pool.reofferFreeUnits()
                log.add("busy=${cart.numBusy}")
            }
        }
        return m.simulate(10.0)
    }

    @Test
    fun aMovedUnitIsOfferedWhenThePoolIsAskedTo() {
        // the unit is allocated in the event itself; R resumes just after it
        assertEquals(listOf("busy=1", "R served@3.0"), moved(move = true, reoffer = true).log)
    }

    @Test
    fun withoutTheCallAMovedUnitIsOfferedToNoOne() {
        assertEquals(listOf("busy=0"), moved(move = true, reoffer = false).log)
    }

    @Test
    fun withNothingChangedTheCallServesNoOne() {
        assertEquals(listOf("busy=0"), moved(move = false, reoffer = true).log)
    }

    /** H holds the only unit from 0 to 2 and calls `reofferFreeUnits()` right after its release; W waits from 1. */
    @Test
    fun aCallInTheEventOfAReleaseOffersTheUnitOnce() {
        val m = RuleModel("ReofferAtRelease")
        val r = Resource(m, "R")
        val pool = ResourcePool(m, listOf(r), "Pool")
        val q = RequestQ(m, "PoolQ")
        m.plan {
            actor("H") {
                val a = seize(pool, queue = q)
                delay(2.0)
                release(a)
                pool.reofferFreeUnits()
                log.add("H done@$time busy=${r.numBusy}")
            }
            actor("W") {
                delay(1.0)
                val a = seize(pool, queue = q)
                log.add("W served@$time")
                delay(5.0)
                release(a)
            }
        }
        m.simulate(20.0)
        assertEquals(listOf("H done@2.0 busy=1", "W served@2.0"), m.log)
        assertEquals(2.0, r.seizeCounter.value, 0.0)
    }

    @Test
    fun theCallIsRefusedWhileTheModelIsNotRunning() {
        val m = RuleModel("ReofferNotRunning")
        val pool = ResourcePool(m, listOf(Resource(m, "R")), "Pool")
        val r = Resource(m, "Plain")
        assertThrows<IllegalStateException> { pool.reofferFreeUnits() }
        assertThrows<IllegalStateException> { r.reofferFreeUnits() }
    }

    /**
     * A plain resource whose queue's request selection rule reads model state: only requests of an open lane are
     * chosen. R holds nothing; A asks at 1 while its lane is closed, and the lane opens at 3.
     */
    @Test
    fun aResourceOffersItsFreeUnitsAgainToo() {
        for (reoffer in listOf(false, true)) {
            val m = RuleModel("ReofferResource$reoffer")
            var open = false
            val q = RequestQ(m, "Q")
            q.requestSelectionRule = RequestSelectionRuleIfc { resource, requestQ ->
                if (open) requestQ.filter { it.resource === resource }.take(1) else emptyList()
            }
            val r = ResourceWithQ(m, "R", capacity = 1, queue = q)
            m.plan {
                actor("A") {
                    delay(1.0)
                    val a = seize(r)
                    log.add("A served@$time")
                    release(a)
                }
                at(3.0) {
                    open = true
                    if (reoffer) r.reofferFreeUnits()
                }
            }
            m.simulate(10.0)
            assertEquals(if (reoffer) listOf("A served@3.0") else emptyList<String>(), m.log, "reoffer=$reoffer")
        }
    }
}

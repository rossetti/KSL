package ksl.modeling.entity

import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A resource removed from the model leaves every pool it belongs to, and `removeResource` takes a member out
 * between runs. Jobs arrive every 2 and hold a unit for 3, so with two members both are used.
 */
class PoolMemberRemovalTest {

    private class Shop(parent: ModelElement) : ProcessModel(parent, "Shop") {
        val r1 = Resource(this, name = "R1")
        val r2 = Resource(this, name = "R2")
        val pool = ResourcePoolWithQ(this, listOf(r1, r2), name = "P")
        val used = mutableSetOf<String>()
        var poolCapacitySeen = -1
        var during: (() -> Unit)? = null

        private inner class Job : Entity() {
            val p: KSLProcess = process {
                val a = seize(pool)
                used.add(a.allocations.first().myResource.name)
                delay(ConstantRV(3.0))
                release(a)
            }
        }

        private fun arrive(e: KSLEvent<Nothing>) {
            poolCapacitySeen = pool.capacity
            activate(Job().p)
            schedule(::arrive, 2.0)
        }

        override fun initialize() {
            used.clear()
            schedule(::arrive, 0.0)
            during?.let { f -> schedule({ _: KSLEvent<Nothing> -> f() }, 5.0) }
        }
    }

    private fun model(name: String): Pair<Model, Shop> {
        val m = Model(name, autoCSVReports = false)
        val shop = Shop(m)
        m.numberOfReplications = 2
        m.lengthOfReplication = 100.0
        return m to shop
    }

    @Test
    fun aMemberRemovedFromTheModelLeavesItsPool() {
        val (m, shop) = model("PoolRemoval1")
        m.removeFromModel(shop.r2)
        m.simulate()
        assertEquals(listOf("R1"), shop.pool.resources.map { it.name })
        assertEquals(1, shop.poolCapacitySeen)
        assertEquals(setOf("R1"), shop.used)
        assertEquals(1.0, shop.pool.numActiveUnits.acrossReplicationStatistic.average, 1.0e-9)
        assertEquals(
            shop.r1.numBusyUnits.acrossReplicationStatistic.average,
            shop.pool.numBusyUnits.acrossReplicationStatistic.average, 1.0e-9
        )
        assertTrue(shop.r2.myResourcePools.isEmpty())
    }

    @Test
    fun aPoolWhoseOnlyMembersWereRemovedCannotRun() {
        val (m, shop) = model("PoolRemoval2")
        m.removeFromModel(shop.r1)
        m.removeFromModel(shop.r2)
        val e = assertThrows<IllegalArgumentException> { m.simulate() }
        assertTrue(e.message!!.contains("no resources in resource pool P"), e.message)
    }

    @Test
    fun removeResourceTakesAMemberOutBetweenRuns() {
        val (m, shop) = model("PoolRemoval3")
        assertTrue(shop.pool.isMember(shop.r2))
        assertTrue(shop.pool.canRemoveResource(shop.r2))
        shop.pool.removeResource(shop.r2)
        assertFalse(shop.pool.isMember(shop.r2))
        assertTrue(shop.r2.myResourcePools.isEmpty())
        // not a member now, and the last member cannot go
        assertFalse(shop.pool.canRemoveResource(shop.r2))
        assertThrows<IllegalArgumentException> { shop.pool.removeResource(shop.r2) }
        assertFalse(shop.pool.canRemoveResource(shop.r1))
        assertThrows<IllegalArgumentException> { shop.pool.removeResource(shop.r1) }
        m.simulate()
        assertEquals(setOf("R1"), shop.used)
    }

    @Test
    fun removeResourceIsRefusedWhileRunning() {
        val (m, shop) = model("PoolRemoval4")
        var allowed = true
        var refused = false
        shop.during = {
            allowed = shop.pool.canRemoveResource(shop.r2)
            refused = runCatching { shop.pool.removeResource(shop.r2) }.isFailure
        }
        m.numberOfReplications = 1
        m.simulate()
        assertFalse(allowed)
        assertTrue(refused)
    }
}

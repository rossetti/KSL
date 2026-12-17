package ksl.modeling.spatial

import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.entity.RequestQ
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A movable resource removed from the model leaves its pools: the list, the name map and the back-reference. */
class MovablePoolMemberRemovalTest {

    private class Shop(parent: ModelElement) : ProcessModel(parent, "Shop") {
        val plane = Euclidean2DPlane()

        init {
            spatialModel = plane
        }

        val a = plane.Point(0.0, 0.0, "A")
        val t1 = MovableResource(this, a, ConstantRV(1.0), "T1")
        val t2 = MovableResource(this, a, ConstantRV(1.0), "T2")
        val pool = MovableResourcePoolWithQ(this, listOf(t1, t2), ConstantRV(1.0), RequestQ(this, "Q"), "Pool")
        val used = mutableSetOf<String>()

        private inner class Job : Entity() {
            val p: KSLProcess = process {
                val allocation = seize(pool, requestLocation = a)
                used.add(allocation.myResource.name)
                delay(3.0)
                release(allocation)
            }
        }

        private fun arrive(e: KSLEvent<Nothing>) {
            activate(Job().p)
            schedule(::arrive, 2.0)
        }

        override fun initialize() {
            used.clear()
            schedule(::arrive, 0.0)
        }
    }

    @Test
    fun aMovableMemberRemovedFromTheModelLeavesItsPool() {
        val m = Model("MovablePoolRemoval", autoCSVReports = false)
        val shop = Shop(m)
        m.removeFromModel(shop.t2)
        m.numberOfReplications = 2
        m.lengthOfReplication = 100.0
        m.simulate()
        assertEquals(listOf("T1"), shop.pool.resources.map { it.name })
        assertEquals(setOf("T1"), shop.pool.resourcesByName.keys)
        assertEquals(setOf("T1"), shop.used)
        assertTrue(shop.t2.myMovableResourcePools.isEmpty())
        assertTrue(shop.t2.myResourcePools.isEmpty())
    }

    @Test
    fun aMovablePoolWhoseOnlyMembersWereRemovedCannotRun() {
        val m = Model("MovablePoolRemovalAll", autoCSVReports = false)
        val shop = Shop(m)
        m.removeFromModel(shop.t1)
        m.removeFromModel(shop.t2)
        m.lengthOfReplication = 100.0
        val e = assertThrows<IllegalArgumentException> { m.simulate() }
        assertTrue(e.message!!.contains("no resources in resource pool Pool"), e.message)
    }
}

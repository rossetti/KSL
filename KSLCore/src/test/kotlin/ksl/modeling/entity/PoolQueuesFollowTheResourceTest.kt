package ksl.modeling.entity

import ksl.modeling.entity.guiderules.RuleModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  A resource that joins a pool is registered on the pool's recorded queues, so units freed on it later reach the
 *  pool's waiting requests, and no longer reach those of the pool it left.
 */
class PoolQueuesFollowTheResourceTest {

    @Test
    @DisplayName("After a transfer, a capacity increase serves the new pool's waiting request and not the old pool's")
    fun capacityIncreaseServesTheNewPool() {
        val m = RuleModel("QueuesFollow")
        val r1 = Resource(m, "R1")
        val r2 = Resource(m, "R2")
        val r3 = Resource(m, "R3")
        val a = ResourcePool(m, listOf(r1, r2), "A")
        val b = ResourcePool(m, listOf(r3), "B")
        val qa = RequestQ(m, "AQ")
        val qb = RequestQ(m, "BQ")
        m.plan {
            at(0.1) { r1.changeCapacity(r1.CapacityChangeNotice(0)) }
            actor("HA") { delay(0.2); val x = seize(a, queue = qa); delay(10.0); release(x) }
            actor("HB") { val x = seize(b, queue = qb); delay(10.0); release(x) }
            actor("WA") { delay(1.0); val x = seize(a, queue = qa); log.add("WA@$time ${x.allocations.single().myResource.name}"); release(x) }
            actor("WB") { delay(1.0); val x = seize(b, queue = qb); log.add("WB@$time ${x.allocations.single().myResource.name}"); release(x) }
            at(2.0) { a.transfer(r1, b) }
            at(4.0) { r1.changeCapacity(r1.CapacityChangeNotice(1)) }
        }
        m.simulate(20.0)
        assertEquals("WB@4.0 R1", m.log.first())
        assertEquals("WA@10.2 R2", m.log.last())
    }

    @Test
    @DisplayName("A pool's own queue is recorded, so a resource joining it is offered to the requests waiting there")
    fun ownQueueIsRecorded() {
        val m = RuleModel("OwnQueue")
        val r1 = Resource(m, "R1")
        val r3 = Resource(m, "R3")
        val a = ResourcePool(m, listOf(r1), "A")
        val b = ResourcePoolWithQ(m, listOf(r3), name = "B")
        m.plan {
            at(0.1) { r1.changeCapacity(r1.CapacityChangeNotice(0)) }
            actor("HB") { val x = seize(b); delay(10.0); release(x) }
            actor("WB") { delay(1.0); val x = seize(b); log.add("WB@$time ${x.allocations.single().myResource.name}"); release(x) }
            at(2.0) { a.transfer(r1, b) }
            at(4.0) { r1.changeCapacity(r1.CapacityChangeNotice(1)) }
        }
        m.simulate(20.0)
        assertEquals("WB@4.0 R1", m.log.first())
    }
}

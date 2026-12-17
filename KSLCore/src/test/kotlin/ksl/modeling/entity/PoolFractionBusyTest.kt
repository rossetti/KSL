package ksl.modeling.entity

import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A pool's fraction busy is its time-averaged busy units over its members' time-averaged active units, as a
 * resource's scheduled utilization is, and it is recorded whenever the pool had active units.
 *
 * Two single-unit members kept busy for 100 time units (an arrival every 0.1, service 1.0). Member B, or both,
 * follow a schedule of capacity 1 for 50, then 0 for 50, under `IGNORE`.
 */
class PoolFractionBusyTest {

    private class Shop(parent: ModelElement, bothScheduled: Boolean) : ProcessModel(parent, "Shop") {
        val a = Resource(this, name = "A")
        val b = Resource(this, name = "B")
        val pool = ResourcePoolWithQ(this, listOf(a, b), name = "P")
        private val schedule = CapacitySchedule(this, 0.0, name = "Shift").apply {
            addItem(1, 50.0)
            addItem(0, 50.0)
        }

        init {
            b.useSchedule(schedule, CapacityChangeRule.IGNORE)
            if (bothScheduled) a.useSchedule(schedule, CapacityChangeRule.IGNORE)
        }

        private inner class Job : Entity() {
            val p: KSLProcess = process {
                val allocation = seize(pool)
                delay(ConstantRV(1.0))
                release(allocation)
            }
        }

        private fun arrive(e: KSLEvent<Nothing>) {
            activate(Job().p)
            schedule(::arrive, 0.1)
        }

        override fun initialize() {
            schedule(::arrive, 0.0)
        }
    }

    private fun run(bothScheduled: Boolean, reps: Int): Shop {
        val model = Model("PoolFractionBusy$bothScheduled", autoCSVReports = false)
        val shop = Shop(model, bothScheduled)
        model.numberOfReplications = reps
        model.lengthOfReplication = 100.0
        model.simulate()
        return shop
    }

    @Test
    fun aPoolDividesByItsMembersTimeAveragedActiveUnits() {
        val shop = run(bothScheduled = false, reps = 1)
        val busy = shop.pool.numBusyUnits.acrossReplicationStatistic.average
        val active = shop.a.numActiveUnits.acrossReplicationStatistic.average +
                shop.b.numActiveUnits.acrossReplicationStatistic.average
        val fraction = shop.pool.fractionBusyUnits.acrossReplicationStatistic.average
        assertEquals(busy / active, fraction, 1.0e-9)
        assertTrue(fraction <= 1.0 + 1.0e-9, "fraction busy $fraction is above 1")
        assertEquals(active, shop.pool.numActiveUnits.acrossReplicationStatistic.average, 1.0e-9)
    }

    @Test
    fun aPoolWithNoCapacityAtTheEndStillRecordsEachReplication() {
        val shop = run(bothScheduled = true, reps = 2)
        assertEquals(2.0, shop.pool.fractionBusyUnits.acrossReplicationStatistic.count, 0.0)
    }
}

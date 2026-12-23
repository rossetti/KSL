package ksl.modeling.entity

import ksl.modeling.entity.guiderules.RuleModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  A pool's number busy and active units follow its members across a transfer. Pool A holds R1 and R2, pool B holds
 *  R3; R1 and R3 are held all run, and the idle R2 moves from A to B at 5 of 10.
 */
class PoolTransferStatisticsTest {

    @Test
    @DisplayName("Each pool's counts are continuous across a transfer, and its fraction busy matches a hand computation")
    fun countsAndFractionBusy() {
        val m = RuleModel("TransferStats")
        val r1 = Resource(m, "R1")
        val r2 = Resource(m, "R2")
        val r3 = Resource(m, "R3")
        val a = ResourcePool(m, listOf(r1, r2), "A")
        val b = ResourcePool(m, listOf(r3), "B")
        val q = RequestQ(m, "Q")
        val seen = mutableListOf<String>()
        m.plan {
            actor("HA") { val x = seize(a, queue = q); delay(20.0); release(x) }
            actor("HB") { val x = seize(b, queue = q); delay(20.0); release(x) }
            at(5.0) {
                a.transfer(r2, b)
                seen.add("A busy=${a.numBusyUnits.value} active=${a.numActiveUnits.value}")
                seen.add("B busy=${b.numBusyUnits.value} active=${b.numActiveUnits.value}")
            }
        }
        m.simulate(10.0)
        assertEquals(listOf("A busy=1.0 active=1.0", "B busy=1.0 active=2.0"), seen)
        // A: one busy over an average of 1.5 active units; B the same
        assertEquals(1.0 / 1.5, a.fractionBusyUnits.acrossReplicationStatistic.average, 1.0e-12)
        assertEquals(1.0 / 1.5, b.fractionBusyUnits.acrossReplicationStatistic.average, 1.0e-12)
        assertEquals(1.5, a.numActiveUnits.acrossReplicationStatistic.average, 1.0e-12)
    }
}

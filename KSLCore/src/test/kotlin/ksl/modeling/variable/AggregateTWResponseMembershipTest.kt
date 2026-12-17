package ksl.modeling.variable

import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** An aggregate equals the sum of its sources, also when a source joins or leaves during a run. */
class AggregateTWResponseMembershipTest {

    private class Holder(parent: ModelElement) : ModelElement(parent, "Holder") {
        val first = TWResponse(this, "First")
        val second = TWResponse(this, "Second")
        val sum = AggregateTWResponse(this, "Sum")
        val seen = mutableListOf<Double>()

        init {
            sum.observe(first)
        }

        override fun initialize() {
            seen.clear()
            schedule({ _: KSLEvent<Nothing> -> first.value = 2.0; second.value = 3.0 }, 1.0)
            schedule({ _: KSLEvent<Nothing> -> sum.observe(second); seen.add(sum.value) }, 2.0)
            schedule({ _: KSLEvent<Nothing> -> second.value = 1.0; seen.add(sum.value) }, 3.0)
            schedule({ _: KSLEvent<Nothing> -> sum.remove(second); seen.add(sum.value) }, 4.0)
            schedule({ _: KSLEvent<Nothing> -> second.value = 7.0; seen.add(sum.value) }, 5.0)
        }

        override fun replicationEnded() {
            // ready for the next replication, as built
            sum.observe(first)
        }
    }

    @Test
    fun aSourceJoiningOrLeavingDuringARunKeepsTheSum() {
        val m = Model("AggregateMembership", autoCSVReports = false)
        val h = Holder(m)
        m.numberOfReplications = 1
        m.lengthOfReplication = 10.0
        m.simulate()
        // joins at 3: 2 + 3; follows it to 1: 2 + 1; leaves: 2; its later change is not counted
        assertEquals(listOf(5.0, 3.0, 2.0, 2.0), h.seen)
    }
}

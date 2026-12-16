/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package ksl.modeling.guidedpath

import ksl.modeling.guidedpath.exceptions.GuidedPathDeadlockException
import ksl.modeling.variable.RandomVariable
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.UniformRV
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Under `END_REPLICATION` a deadlock ends only its replication, is counted once in it, and its time is
 * observed in `TimeToDeadlock`; under `THROW` it still ends the run.
 *
 * A to B is a two-way link of three 12-ft zones; B to D and C to B are one-way, one zone each; carts
 * travel at 10 ft/min. Outbound starts on the link's first zone bound for D, holding B from 2.4 to 3.6.
 * Inbound starts at C bound for A, sent at a time drawn from Uniform(0, 8); it reaches B 1.2 later. If
 * it holds B before Outbound needs it, at 2.4, each holds what the other needs: a deadlock at 2.4.
 * Otherwise it waits for Outbound to pass and goes on.
 */
class DeadlockPolicyTest {

    private class Crossing(parent: ModelElement, policy: GuidedPathDeadlockPolicy?) : ModelElement(parent, "Crossing") {
        val network: GuidedPathNetwork = GuidedPathNetwork.builder("Crossing")
            .link("Both", "A", "B", length = 36.0, zoneLength = 12.0, type = LinkType.BIDIRECTIONAL)
            .link("Out", "B", "D", length = 12.0, zoneLength = 12.0)
            .link("In", "C", "B", length = 12.0, zoneLength = 12.0)
            .build()
        val system = GuidedPathTransportSystem(this, network, name = "Sys")
        val outbound = GuidedTransporter(system, TransporterPlacement.OnZone("Both.Zone1"), ConstantRV(10.0), name = "Outbound")
        val inbound = GuidedTransporter(system, TransporterPlacement.At("C"), ConstantRV(10.0), name = "Inbound")
        val sendTime = RandomVariable(this, UniformRV(0.0, 8.0, 3), name = "SendTime")
        val timeToDeadlock = mutableListOf<Double>()
        val deadlocks = mutableListOf<Double>()

        init {
            if (policy != null) system.deadlockPolicy = policy
        }

        override fun initialize() {
            schedule({ _: KSLEvent<Nothing> -> outbound.sendTo("D") }, 0.0)
            schedule({ _: KSLEvent<Nothing> -> inbound.sendTo("A") }, sendTime.value)
        }

        override fun afterReplication() {
            system.timeToDeadlock?.let { timeToDeadlock.add(it.value) }
            deadlocks.add(system.numDeadlocksDetected.value)
        }
    }

    private fun model(policy: GuidedPathDeadlockPolicy?, reps: Int = 10): Pair<Model, Crossing> {
        val m = Model("DeadlockPolicy", autoCSVReports = false)
        val c = Crossing(m, policy)
        m.numberOfReplications = reps
        m.lengthOfReplication = 20.0
        return m to c
    }

    /** The send time of each replication: the stream's start, then one substream further each time. */
    private fun sendTimes(reps: Int): List<Double> {
        val rv = UniformRV(0.0, 8.0, 3)
        rv.resetStartStream()
        return List(reps) { i ->
            if (i > 0) rv.advanceToNextSubStream()
            rv.value
        }
    }

    @Test
    fun endingTheReplicationLetsEveryReplicationRunAndCountsEachDeadlockOnce() {
        val (m, c) = model(GuidedPathDeadlockPolicy.END_REPLICATION)
        m.simulate()
        val deadlocked = sendTimes(10).map { it + 1.2 < 2.4 }
        assertTrue(deadlocked.any { it } && deadlocked.any { !it }, "the stream must give both cases: $deadlocked")
        assertEquals(deadlocked.map { if (it) 1.0 else 0.0 }, c.deadlocks)
        assertEquals(deadlocked.map { if (it) 2.4 else 20.0 }, c.timeToDeadlock.map { Math.round(it * 1.0e9) / 1.0e9 })
        assertEquals(
            deadlocked.count { it } / 10.0,
            c.system.numDeadlocksDetected.acrossReplicationStatistic.average, 1.0e-12
        )
    }

    @Test
    fun throwingIsStillTheDefault() {
        val (m, c) = model(null)
        assertEquals(GuidedPathDeadlockPolicy.THROW, c.system.deadlockPolicy)
        assertEquals(null, c.system.timeToDeadlock)
        val first = sendTimes(10).indexOfFirst { it + 1.2 < 2.4 }
        assertTrue(first >= 0)
        assertFailsWith<GuidedPathDeadlockException> { m.simulate() }
        assertEquals(first, c.deadlocks.size)
    }

    @Test
    fun thePolicyCannotChangeWhileTheModelRuns() {
        val (m, c) = model(GuidedPathDeadlockPolicy.END_REPLICATION, reps = 1)
        var refused = false
        object : ModelElement(m, "Changer") {
            override fun initialize() {
                schedule({ _: KSLEvent<Nothing> ->
                    refused = runCatching { c.system.deadlockPolicy = GuidedPathDeadlockPolicy.THROW }.isFailure
                }, 1.0)
            }
        }
        m.simulate()
        assertTrue(refused)
    }

    @Test
    fun theStringControlSetsThePolicy() {
        val (m, c) = model(null)
        val control = m.controls().stringControl("${c.system.name}.deadlockPolicyName")!!
        assertEquals("THROW", control.value)
        control.value = "END_REPLICATION"
        assertEquals(GuidedPathDeadlockPolicy.END_REPLICATION, c.system.deadlockPolicy)
        assertTrue(c.system.timeToDeadlock != null)
    }
}

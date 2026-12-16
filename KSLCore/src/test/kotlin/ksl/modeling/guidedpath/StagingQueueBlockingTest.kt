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

import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.MovePurpose
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A guided transporter queued behind the one parked at its staging area reads BLOCKED but counts in
 * none of the blocking statistics; a block behind a transporter still driving in, or behind one that
 * has been sent away, counts as usual.
 *
 * A to C is 40 ft in four zones, C to S one 10-ft zone, S back to A 20 ft in two. The lead, at 1 ft/min,
 * starts at C and goes home to S, arriving at 10. The follower, at 10 ft/min, starts at A and goes to S
 * too; it reaches C at 4 and is blocked behind the lead, which still holds C, until 10, and from 11
 * waits behind the parked lead. At 50 the lead is sent back to A and holds S until it has crossed the
 * first 10-ft zone, at 60.
 */
class StagingQueueBlockingTest {

    private class Home(
        parent: ModelElement,
        private val followerPurpose: MovePurpose,
        private val seizeLeadAt: Double? = null
    ) : ProcessModel(parent, "Home") {
        val net = GuidedPathNetwork.builder("Line")
            .intersection("A").intersection("C").intersection("S")
            .link("AC", "A", "C", length = 40.0, zoneLength = 10.0)
            .link("Approach", "C", "S", length = 10.0, zoneLength = 10.0)
            .link("Back", "S", "A", length = 20.0, zoneLength = 10.0)
            .build()

        init {
            spatialModel = net
        }

        val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        val lead = GuidedTransporter(sys, TransporterPlacement.At("C"), ConstantRV(1.0), name = "Lead")
        val follower = GuidedTransporter(sys, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Follower")
        val leads = GuidedTransporterPoolWithQ(this, sys, listOf(lead), name = "Leads")
        var blockedAt30 = Double.NaN
        var stateAt30: TransporterState? = null
        var numBlockedAt30 = Double.NaN

        private inner class Driver(val cart: GuidedTransporter, val purpose: MovePurpose) : Entity() {
            val p: KSLProcess = process {
                driveTo(cart, net.requireLocation("S"), purpose)
            }
        }

        private inner class Borrower : Entity() {
            val p: KSLProcess = process {
                // allocated where it stands for ten minutes: parked, but not parked for good
                val a = seize(leads, net.requireLocation("S"))
                delay(10.0)
                release(a)
            }
        }

        private inner class Dispatcher : Entity() {
            val p: KSLProcess = process {
                driveTo(lead, net.requireLocation("A"))
            }
        }

        override fun initialize() {
            activate(Driver(lead, MovePurpose.HOME).p)
            activate(Driver(follower, followerPurpose).p)
            activate(Dispatcher().p, 50.0)
            seizeLeadAt?.let { activate(Borrower().p, it) }
            schedule<Nothing>({
                blockedAt30 = follower.cumulativeBlockedTime
                stateAt30 = follower.transporterState
                numBlockedAt30 = sys.numTransportersBlocked.value
            }, 30.0)
        }
    }

    private fun run(followerPurpose: MovePurpose = MovePurpose.HOME, seizeLeadAt: Double? = null): Home {
        val model = Model("StagingQueueBlocking", autoCSVReports = false)
        val home = Home(model, followerPurpose, seizeLeadAt)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        model.simulate()
        return home
    }

    @Test
    fun aCartQueuedAtItsStagingAreaReadsBlockedButIsNotCounted() {
        val home = run()
        assertEquals(TransporterState.BLOCKED, home.stateAt30)
        assertEquals(0.0, home.numBlockedAt30)
        // blocked behind the lead while it drove in, 4 to 10, and nothing since
        assertEquals(6.0, home.blockedAt30, 1.0e-9)
    }

    @Test
    fun aCartWhoseParkedLeaderIsSentAwayIsBlockedUntilItCanMove() {
        val home = run()
        // 4 to 10, and 50 to 60 while the lead leaves S
        assertEquals(16.0, home.follower.cumulativeBlockedTime, 1.0e-9)
        // the block at 4, and the staging wait that became a block at 50
        assertEquals(2.0, home.follower.numTimesBlocked.value)
        assertEquals(0.16, home.follower.fracTimeBlocked.acrossReplicationStatistic.average, 1.0e-9)
        assertEquals(0.16, home.sys.numTransportersBlocked.acrossReplicationStatistic.average, 1.0e-9)
    }

    @Test
    fun aCartNotGoingHomeIsBlockedBehindAParkedCart() {
        val home = run(MovePurpose.SERVICE)
        // 4 to 10 behind the lead driving in, then from 11, behind the parked lead, to 60: it is not
        // queuing to park, so that wait is a block
        assertEquals(55.0, home.follower.cumulativeBlockedTime, 1.0e-9)
        assertEquals(0.55, home.follower.fracTimeBlocked.acrossReplicationStatistic.average, 1.0e-9)
    }

    @Test
    fun aCartBehindAParkedCartThatIsAllocatedIsBlockedWhileItIsBusy() {
        // the lead is seized where it stands from 30 to 40: 4 to 10, 30 to 40, and 50 to 60
        val home = run(seizeLeadAt = 30.0)
        assertEquals(26.0, home.follower.cumulativeBlockedTime, 1.0e-9)
        assertEquals(3.0, home.follower.numTimesBlocked.value)
    }

    /**
     * A loop A to B and back, 40 ft each way in 10-ft zones, and a 10-ft spur from B to its dead end P.
     * The lead, at B, goes home to P and parks there at 1; the follower, from A, goes home to P too and
     * waits at the spur's mouth from 4.
     */
    private class SpurHome(parent: ModelElement) : ProcessModel(parent, "SpurHome") {
        val net = GuidedPathNetwork.builder("SpurLine")
            .intersection("A").intersection("B").intersection("P")
            .link("AB", "A", "B", length = 40.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 40.0, zoneLength = 10.0)
            .link("Spur", "B", "P", length = 10.0, zoneLength = 10.0, type = LinkType.SPUR)
            .build()

        init {
            spatialModel = net
        }

        val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        val lead = GuidedTransporter(sys, TransporterPlacement.At("B"), ConstantRV(10.0), name = "Lead")
        val follower = GuidedTransporter(sys, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Follower")

        private inner class Driver(val cart: GuidedTransporter) : Entity() {
            val p: KSLProcess = process {
                driveTo(cart, net.requireLocation("P"), MovePurpose.HOME)
            }
        }

        override fun initialize() {
            activate(Driver(lead).p)
            activate(Driver(follower).p)
        }
    }

    @Test
    fun aCartWaitingAtTheMouthOfASpurParkedInIsAStagingWait() {
        val model = Model("SpurStaging", autoCSVReports = false)
        val home = SpurHome(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        model.simulate()
        assertEquals(TransporterState.BLOCKED, home.follower.transporterState)
        assertEquals(0.0, home.follower.cumulativeBlockedTime, 1.0e-9)
        assertEquals(0.0, home.follower.numTimesBlocked.value)
        assertEquals(0.0, home.sys.numTransportersBlocked.acrossReplicationStatistic.average, 0.0)
    }
}

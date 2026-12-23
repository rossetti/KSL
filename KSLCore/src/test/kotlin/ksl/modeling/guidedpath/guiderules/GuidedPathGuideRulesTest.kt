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

package ksl.modeling.guidedpath.guiderules

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import java.io.StringWriter
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ksl.animation.AnimationCapture
import ksl.animation.AnimationEvent
import ksl.animation.JsonLinesAnimationOutput
import ksl.modeling.entity.KSLProcess
import ksl.modeling.entity.ProcessModel
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.GuidedTransporterPoolWithQ
import ksl.modeling.guidedpath.LinkType
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.guidedpath.TransporterState
import ksl.modeling.guidedpath.exceptions.GuidedPathNetworkException
import ksl.modeling.guidedpath.rules.MoveToStagingAreaRule
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.junit.jupiter.api.DisplayName

/**
 *  Rules stated in the guided-path guide (`ksl-guidedpath.md`, "...animate it?"):
 *
 *  - an entity's own `moveTo` over a guide-path network records the intersections it passes through
 *    (`waypoints` on `MoveStarted`), so it is drawn along the path;
 *  - positions laid out from link lengths are marked as proposed (`positionsProposed`), and given
 *    coordinates are not.
 *
 *  And ("...stop a transporter where it stands?", "...decompose the transport?"):
 *
 *  - a gate's halt wakes a driver, whose `driveTo` returns false with the transporter `isHalted`;
 *  - an entity riding keeps waiting, and its `guidedTransport` completes at the destination once the
 *    transporter is resumed, the halt counted in its ride time;
 *  - while it carries an entity, a transporter `isOnRequestJourney`, and `driveTo` from elsewhere raises;
 *  - `driveTo` moves a claimed transporter empty, with nothing boarding it.
 *
 *  And ("...handle a deadlock in a parameter sweep?"): under `END_REPLICATION` a deadlock ends only its
 *  replication; `NumDeadlocksDetected` averages the fraction deadlocked and `TimeToDeadlock` is observed.
 *
 *  And (section 6): a cart queued at its staging area reads BLOCKED but is not counted as blocked; the
 *  two-way-link warning is given once for a network built again; a spur drawn from its dead end is
 *  refused; and an entity's own `moveTo` on a network takes the shortest-path distance, head on along
 *  a two-way link included.
 */
class GuidedPathGuideRulesTest {

    /** A walker goes from A to C over A-B-C on [network], which a transport system also uses. */
    private class Walk(parent: ModelElement, val network: GuidedPathNetwork) : ProcessModel(parent, "Walk") {
        init {
            spatialModel = network
        }

        val system = GuidedPathTransportSystem(this, network, name = "Sys")

        private inner class Walker : Entity() {
            val p: KSLProcess = process {
                currentLocation = network.requireLocation("A")
                moveTo(network.requireLocation("C"), 1.0)
            }
        }

        override fun initialize() {
            activate(Walker().p)
        }
    }

    private fun capture(network: GuidedPathNetwork): List<AnimationEvent> {
        val model = Model("GuidedPathGuideRules", autoCSVReports = false)
        Walk(model, network)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        val text = StringWriter()
        AnimationCapture(model, JsonLinesAnimationOutput(text)).use { model.simulate() }
        return text.toString().lines().drop(1).filter { it.isNotBlank() }.map { AnimationEvent.decodeFromLine(it) }
    }

    private fun line(withCoordinates: Boolean): GuidedPathNetwork {
        val b = GuidedPathNetwork.builder("Line")
        if (withCoordinates) {
            b.intersection("A", x = 0.0, y = 0.0).intersection("B", x = 10.0, y = 0.0).intersection("C", x = 10.0, y = 20.0)
        }
        return b.link("AB", "A", "B", length = 10.0, zoneLength = 5.0)
            .link("BC", "B", "C", length = 20.0, zoneLength = 5.0)
            .build()
    }

    @Test
    fun aMoveToOverAGuidePathRecordsTheIntersectionsItPasses() {
        val move = capture(line(withCoordinates = true)).filterIsInstance<AnimationEvent.MoveStarted>().single()
        assertEquals(listOf("B"), move.waypoints.map { it.name })
        assertEquals(10.0, move.waypoints.single().distance)
    }

    @Test
    fun laidOutPositionsAreMarkedProposedAndGivenOnesAreNot() {
        val laidOut = capture(line(withCoordinates = false)).filterIsInstance<AnimationEvent.GuidedPathDefined>().single()
        assertTrue(laidOut.positionsProposed)
        val given = capture(line(withCoordinates = true)).filterIsInstance<AnimationEvent.GuidedPathDefined>().single()
        assertFalse(given.positionsProposed)
    }

    /**
     * A cart on A to B, 100 ft in ten zones at 10 ft/min, halted once after its first zone and resumed
     * at time 5. Either a driver drives it to B, or a part rides it to B while another entity tries to
     * drive it at time 3.
     */
    private class Halted(parent: ModelElement, private val riding: Boolean) : ProcessModel(parent, "Halted") {
        val net = GuidedPathNetwork.builder("AB")
            .intersection("A").intersection("B")
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 100.0, zoneLength = 10.0)
            .build()

        init {
            spatialModel = net
        }

        val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        val cart = GuidedTransporter(sys, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Cart")
        val pool = GuidedTransporterPoolWithQ(this, sys, listOf(cart), name = "Pool")
        private var halted = false
        var arrived: Boolean? = null
        var haltedWhenWoken = false
        var rideTime = Double.NaN
        var onRequestJourney = false
        var refused = false

        private inner class Driver : Entity() {
            val p: KSLProcess = process {
                arrived = driveTo(cart, net.requireLocation("B"))
                haltedWhenWoken = cart.isHalted
            }
        }

        private inner class Part : Entity() {
            val p: KSLProcess = process {
                currentLocation = net.requireLocation("A")
                rideTime = guidedTransport(pool, "B", "A").rideTime
            }
        }

        private inner class Other : Entity() {
            val p: KSLProcess = process {
                onRequestJourney = cart.isOnRequestJourney
                try {
                    driveTo(cart, net.requireLocation("A"))
                } catch (e: IllegalStateException) {
                    refused = true
                }
            }
        }

        override fun initialize() {
            halted = false
            cart.attachMovementGate { _, _ -> if (!halted) { halted = true; false } else true }
            if (riding) {
                activate(Part().p)
                activate(Other().p, 3.0)
                schedule<Nothing>({ sys.resumeHaltedTransporter(cart) }, 5.0)
            } else {
                activate(Driver().p)
            }
        }
    }

    private fun halted(riding: Boolean): Halted {
        val model = Model("GuidedPathGuideRules", autoCSVReports = false)
        val h = Halted(model, riding)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        model.simulate()
        return h
    }

    @Test
    fun aHaltWakesADriverWhoSeesTheTransporterHalted() {
        val h = halted(riding = false)
        assertEquals(false, h.arrived)
        assertTrue(h.haltedWhenWoken)
    }

    @Test
    fun aRiderKeepsWaitingAndArrivesOnceTheTransporterIsResumed() {
        val h = halted(riding = true)
        assertEquals(14.0, h.rideTime, 1.0e-9)
        assertTrue(h.onRequestJourney)
        assertTrue(h.refused)
    }

    /** A cart claimed at A and driven, empty, to B, its state read at time 5. */
    private class ClaimAndDrive(parent: ModelElement) : ProcessModel(parent, "ClaimAndDrive") {
        val net = GuidedPathNetwork.builder("AB")
            .intersection("A").intersection("B")
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 100.0, zoneLength = 10.0)
            .build()

        init {
            spatialModel = net
        }

        val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        val cart = GuidedTransporter(sys, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Cart")
        val pool = GuidedTransporterPoolWithQ(this, sys, listOf(cart), name = "Pool")
        var stateAt5: TransporterState? = null
        var arrived = false

        private inner class Driver : Entity() {
            val p: KSLProcess = process {
                currentLocation = net.requireLocation("A")
                val request = requestGuidedTransporter(pool, "A")
                arrived = driveTo(cart, net.requireLocation("B"))
                releaseGuidedTransporter(request, pool)
            }
        }

        override fun initialize() {
            activate(Driver().p)
            schedule<Nothing>({ stateAt5 = cart.transporterState }, 5.0)
        }
    }

    @Test
    fun driveToMovesAClaimedTransporterEmpty() {
        val model = Model("GuidedPathGuideRules", autoCSVReports = false)
        val c = ClaimAndDrive(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        model.simulate()
        assertEquals(TransporterState.MOVING_EMPTY, c.stateAt5)
        assertTrue(c.arrived)
    }

    @Test
    fun underEndReplicationADeadlockEndsOnlyItsReplication() {
        val model = Model("GuidedPathGuideRules", autoCSVReports = false)
        val holder = object : ModelElement(model, "HeadOn") {
            val network = GuidedPathNetwork.builder("HeadOn")
                .link("Both", "A", "B", length = 36.0, zoneLength = 12.0, type = LinkType.BIDIRECTIONAL)
                .build()
            val system = GuidedPathTransportSystem(this, network, name = "Sys")
            val outbound = GuidedTransporter(system, TransporterPlacement.OnZone("Both.Zone1"), ConstantRV(10.0), name = "Outbound")
            val inbound = GuidedTransporter(system, TransporterPlacement.At("B"), ConstantRV(10.0), name = "Inbound")
            var replications = 0

            override fun initialize() {
                schedule<Nothing>({ outbound.sendTo("B") }, 0.0)
                schedule<Nothing>({ inbound.sendTo("A") }, 0.5)
            }

            override fun afterReplication() {
                replications++
            }
        }
        holder.system.deadlockPolicyName = "END_REPLICATION"
        model.numberOfReplications = 3
        model.lengthOfReplication = 50.0
        model.simulate()
        assertEquals(3, holder.replications)
        assertEquals(1.0, holder.system.numDeadlocksDetected.acrossReplicationStatistic.average, 0.0)
        val time = holder.system.timeToDeadlock!!.acrossReplicationStatistic
        assertEquals(3.0, time.count, 0.0)
        assertTrue(time.average < 50.0)
    }

    /** Three carts on a loop with a staging area at S; one parks there, the others queue behind it. */
    private class Staging(parent: ModelElement) : ProcessModel(parent, "Staging") {
        val network: GuidedPathNetwork = GuidedPathNetwork.builder("Loop")
            .intersection("A").intersection("B").intersection("C").intersection("S")
            .link("L1", "A", "B", length = 40.0, zoneLength = 10.0)
            .link("L2", "B", "C", length = 40.0, zoneLength = 10.0)
            .link("Approach", "C", "S", length = 30.0, zoneLength = 10.0)
            .link("L3", "S", "A", length = 20.0, zoneLength = 10.0)
            .build()

        init {
            spatialModel = network
        }

        val system = GuidedPathTransportSystem(this, network, name = "Sys")
        val parked = GuidedTransporter(system, TransporterPlacement.At("S"), ConstantRV(10.0), name = "Parked")
        val worker = GuidedTransporter(system, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Worker")
        val pool = GuidedTransporterPoolWithQ(
            this, system, listOf(parked, worker), idleDispositionRule = MoveToStagingAreaRule("S"), name = "Carts"
        )

        private inner class Part : Entity() {
            val p: KSLProcess = process {
                currentLocation = network.requireLocation("A")
                guidedTransport(pool, destination = "B", pickupLocation = "A")
            }
        }

        override fun initialize() {
            activate(Part().p, 1.0)
        }
    }

    @Test
    fun aCartQueuedAtItsStagingAreaReadsBlockedButIsNotCounted() {
        val model = Model("GuidedPathGuideRules", autoCSVReports = false)
        val s = Staging(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        model.simulate()
        assertEquals(TransporterState.BLOCKED, s.worker.transporterState)
        assertEquals(0.0, s.worker.fracTimeBlocked.acrossReplicationStatistic.average, 0.0)
        assertEquals(0.0, s.worker.numTimesBlocked.acrossReplicationStatistic.average, 0.0)
        assertEquals(0.0, s.system.numTransportersBlocked.acrossReplicationStatistic.average, 0.0)
        assertTrue(s.worker.fracTimeInStagingQueue.acrossReplicationStatistic.average > 0.0)
    }

    @Test
    fun theTwoWayLinkWarningIsGivenOnceForANetworkBuiltAgain() {
        val logger = LoggerFactory.getLogger(GuidedPathNetwork::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        logger.addAppender(appender)
        try {
            repeat(2) {
                GuidedPathNetwork.builder("GuideRuleTwoWay")
                    .link("Both", "A", "B", length = 10.0, zoneLength = 10.0, type = LinkType.BIDIRECTIONAL)
                    .build()
            }
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        assertEquals(1, appender.list.count { it.level == Level.WARN && "bidirectional" in it.formattedMessage })
    }

    @Test
    fun aSpurDrawnFromItsDeadEndIsRefused() {
        val e = assertFailsWith<GuidedPathNetworkException> {
            GuidedPathNetwork.builder("BackwardSpur")
                .link("L1", "A", "B", length = 40.0, zoneLength = 10.0)
                .link("L2", "B", "A", length = 40.0, zoneLength = 10.0)
                // the dead end, D, is where the spur starts rather than where it ends
                .link("Spur", "D", "B", length = 10.0, zoneLength = 10.0, type = LinkType.SPUR)
                .build()
        }
        assertTrue("Spur" in (e.message ?: ""), e.message)
    }

    /** Two walkers set off head on along one two-way link of 30 ft at 3 ft/min. */
    private class HeadOnWalk(parent: ModelElement) : ProcessModel(parent, "HeadOnWalk") {
        val net = GuidedPathNetwork.builder("HeadOnWalk")
            .link("Both", "A", "B", length = 30.0, zoneLength = 30.0, type = LinkType.BIDIRECTIONAL)
            .build()

        init {
            spatialModel = net
        }

        val system = GuidedPathTransportSystem(this, net, name = "Sys")
        val arrivals = mutableListOf<Double>()

        private inner class Walker(val from: String, val to: String) : Entity() {
            val p: KSLProcess = process {
                currentLocation = net.requireLocation(from)
                moveTo(to, 3.0)
                arrivals.add(time)
            }
        }

        override fun initialize() {
            activate(Walker("A", "B").p)
            activate(Walker("B", "A").p)
        }
    }

    @Test
    fun anEntitysOwnMoveToOnANetworkTakesOnlyTheShortestPathDistance() {
        val model = Model("GuidedPathGuideRules", autoCSVReports = false)
        val w = HeadOnWalk(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        model.simulate()
        assertEquals(listOf(10.0, 10.0), w.arrivals)
    }

    /**
     *  Rules stated in "...watch a transporter move?" and "...stop a transporter where it stands?": a
     *  callback may not command a vehicle, and the same command from an event scheduled with no delay
     *  works; a gate's refusal records its name.
     */
    @Test
    @DisplayName("A halted listener resumes its transporter from a zero-delay event, and the journey completes")
    fun zeroDelayEventFromAListenerWorks() {
        val shop = ksl.modeling.guidedpath.hooks.GuidedHookShop.run { s ->
            val c = s.cart("Cart", ksl.modeling.guidedpath.TransporterPlacement.At("A"), listOf("B"))
            var refused = false
            c.addMovementGate("once") { _, _ -> if (refused) true else { refused = true; false } }
            c.attachMovementListener(object : ksl.modeling.guidedpath.GuidedMovementListenerIfc<ksl.modeling.guidedpath.GuidedTransporter> {
                override fun halted(vehicle: ksl.modeling.guidedpath.GuidedTransporter, zone: ksl.modeling.guidedpath.Zone, gateName: String?) {
                    assertEquals("once", gateName)
                    s.soon { s.system.resumeHaltedTransporter(vehicle) }
                }
            })
        }
        assertEquals(listOf(false), shop.outcomes.getValue("Cart"), "the driver woke to the halt")
        assertFalse(shop.carts[0].isHalted, "the zero-delay event resumed it")
        assertEquals("B", shop.carts[0].currentLocation.name)
    }
}

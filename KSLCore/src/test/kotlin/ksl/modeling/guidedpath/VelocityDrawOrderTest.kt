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
import ksl.utilities.random.rvariable.UniformRV
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Each move of a guided transporter takes the next velocity on its stream: none is drawn at the
 * start of a replication, under per-zone sampling the move itself takes none, a tow takes none, and
 * reading the velocity while idle does not use one up.
 */
class VelocityDrawOrderTest {

    /** One cart, velocity Uniform(5, 15) on stream 5, at A; A to B is 100 ft in ten 10-ft zones. */
    private class OneTrip(
        parent: ModelElement,
        sampling: VelocitySampling = VelocitySampling.PER_MOVE,
        private val reads: Int = 0,
        private val towFirst: Boolean = false
    ) : ProcessModel(parent, "OneTrip") {
        val net = GuidedPathNetwork.builder("AB")
            .intersection("A").intersection("B")
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 100.0, zoneLength = 10.0)
            .build()
        val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        val cart = GuidedTransporter(sys, TransporterPlacement.At("A"), UniformRV(5.0, 15.0, 5), name = "Cart")
        val pool = GuidedTransporterPoolWithQ(this, sys, listOf(cart), name = "Pool")
        var tripTime = Double.NaN
        val velocitiesRead = mutableListOf<Double>()

        init {
            spatialModel = net
            cart.velocitySampling = sampling
        }

        inner class Part : Entity() {
            val p: KSLProcess = process {
                currentLocation = net.requireLocation("A")
                repeat(reads) { velocitiesRead.add(cart.currentVelocity) }
                if (towFirst) {
                    // pushed to B and back by somebody else, then the trip under its own power
                    for (to in listOf("B", "A")) {
                        cart.towVelocity = 2.0
                        val queue = cart.beginTravelTo(net.requireLocation(to), MovePurpose.TOW, this@Part)
                        if (queue != null) hold(queue)
                        cart.towVelocity = null
                    }
                }
                val start = time
                guidedTransport(pool, "B", "A")
                tripTime = time - start
            }
        }

        override fun initialize() {
            activate(Part().p)
        }
    }

    private fun run(sampling: VelocitySampling = VelocitySampling.PER_MOVE, reads: Int = 0, towFirst: Boolean = false): OneTrip {
        val model = Model("VelocityDrawOrder", autoCSVReports = false)
        val shop = OneTrip(model, sampling, reads, towFirst)
        model.numberOfReplications = 1
        model.lengthOfReplication = 1000.0
        model.simulate()
        return shop
    }

    /** The first [n] values of stream 5, read from its start. */
    private fun draws(n: Int): List<Double> {
        val rv = UniformRV(5.0, 15.0, 5)
        rv.resetStartStream()
        return List(n) { rv.value }
    }

    @Test
    fun theFirstMoveUsesTheFirstDraw() {
        assertEquals(100.0 / draws(1)[0], run().tripTime, 1.0e-9)
    }

    @Test
    fun perZoneSamplingUsesTheFirstTenDrawsForTenZones() {
        val expected = draws(10).sumOf { 10.0 / it }
        assertEquals(expected, run(VelocitySampling.PER_ZONE).tripTime, 1.0e-9)
    }

    @Test
    fun aTowTakesNoDraw() {
        assertEquals(100.0 / draws(1)[0], run(towFirst = true).tripTime, 1.0e-9)
    }

    @Test
    fun readingTheVelocityWhileIdleShowsTheNextMovesVelocityAndUsesNothing() {
        val shop = run(reads = 5)
        val first = draws(1)[0]
        assertEquals(List(5) { first }, shop.velocitiesRead)
        assertEquals(100.0 / first, shop.tripTime, 1.0e-9)
    }

    /**
     * The cart is halted by a gate after its first zone, at 10 / v; the driver, woken, reads its velocity
     * and sends it on to B again at 5, as a fleet re-issues a journey after an interruption.
     */
    private class Reissue(parent: ModelElement) : ProcessModel(parent, "Reissue") {
        val net = GuidedPathNetwork.builder("AB")
            .intersection("A").intersection("B")
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 100.0, zoneLength = 10.0)
            .build()
        val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        val cart = GuidedTransporter(sys, TransporterPlacement.At("A"), UniformRV(5.0, 15.0, 5), name = "Cart")
        private var halted = false
        var velocityWhileHalted = Double.NaN
        var arrivedAt = Double.NaN

        init {
            spatialModel = net
        }

        private inner class Driver : Entity() {
            val p: KSLProcess = process {
                val b = net.requireLocation("B")
                if (!driveTo(cart, b)) {
                    velocityWhileHalted = cart.currentVelocity
                    delay(5.0 - time)
                    driveTo(cart, b)
                }
                arrivedAt = time
            }
        }

        override fun initialize() {
            halted = false
            cart.attachMovementGate { _, _ -> if (!halted) { halted = true; false } else true }
            activate(Driver().p)
        }
    }

    @Test
    fun aJourneyReissuedToTheSameDestinationKeepsItsVelocity() {
        val model = Model("ReissueModel", autoCSVReports = false)
        val r = Reissue(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 1000.0
        model.simulate()
        val first = draws(1)[0]
        assertEquals(first, r.velocityWhileHalted, 0.0)
        // ten minutes and ninety feet more at the first velocity, from 5
        assertEquals(5.0 + 90.0 / first, r.arrivedAt, 1.0e-9)
    }

    /**
     * The cart, from A, is blocked behind a cart parked on the fifth zone of A to B by 8 at the latest.
     * At 20 it is sent to B again; at 25 its velocity is read while it is still blocked.
     */
    private class BlockedReissue(parent: ModelElement) : ProcessModel(parent, "BlockedReissue") {
        val net = GuidedPathNetwork.builder("AB")
            .intersection("A").intersection("B")
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 100.0, zoneLength = 10.0)
            .build()
        val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        val cart = GuidedTransporter(sys, TransporterPlacement.At("A"), UniformRV(5.0, 15.0, 5), name = "Cart")
        val blocker = GuidedTransporter(sys, TransporterPlacement.OnZone("AB.Zone5"), ConstantRV(10.0), name = "Blocker")
        var stateAt25: TransporterState? = null
        var velocityAt25 = Double.NaN

        override fun initialize() {
            schedule<Nothing>({ cart.sendTo("B") }, 0.0)
            schedule<Nothing>({ cart.sendTo("B") }, 20.0)
            schedule<Nothing>({ stateAt25 = cart.transporterState; velocityAt25 = cart.currentVelocity }, 25.0)
        }
    }

    @Test
    fun aBlockedTransporterSentAgainToItsDestinationKeepsItsVelocity() {
        val model = Model("BlockedReissueModel", autoCSVReports = false)
        val r = BlockedReissue(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 50.0
        model.simulate()
        assertEquals(TransporterState.BLOCKED, r.stateAt25)
        assertEquals(draws(1)[0], r.velocityAt25, 0.0)
    }
}

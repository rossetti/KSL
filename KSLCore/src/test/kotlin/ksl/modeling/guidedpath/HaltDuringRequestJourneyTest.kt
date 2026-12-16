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
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A movement gate that halts a transporter while it fetches or carries an entity for a pool request
 * keeps that entity waiting; the request completes when the transporter is resumed and reaches its
 * destination. Another waiter cannot take such a transporter over.
 */
class HaltDuringRequestJourneyTest {

    /**
     * A cart at A; A to B is 100 ft in ten 10-ft zones at 10 ft/min. The gate halts the cart once,
     * after its first zone, and [resumeAt] resumes it, if given. The part starts at [partAt] and rides
     * to B; from B, the cart first fetches it empty.
     */
    private class HaltShop(
        parent: ModelElement,
        private val resumeAt: Double?,
        private val partAt: String = "A",
        private val rideTo: String = "B",
        private val intruderAt: Double? = null
    ) : ProcessModel(parent, "HaltShop") {
        val net = GuidedPathNetwork.builder("AB")
            .intersection("A").intersection("B")
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 100.0, zoneLength = 10.0)
            .build()
        val sys = GuidedPathTransportSystem(this, net, name = "Sys")
        val cart = GuidedTransporter(sys, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Cart")
        val pool = GuidedTransporterPoolWithQ(this, sys, listOf(cart), name = "Pool")
        private var halted = false

        var result: GuidedTransportResult? = null
        var approachTime = Double.NaN
        var approachEndedAt = Double.NaN
        var partEndedAt: String? = null
        val cartStartedAt = mutableListOf<String>()
        var onRequestJourneyBeforeIntruding = false
        var intrusion: Throwable? = null
        var movingWhileHalted = Double.NaN
        var movingAfterResume = Double.NaN

        init {
            spatialModel = net
        }

        inner class Part : Entity("Part") {
            val p: KSLProcess = process {
                cartStartedAt.add(cart.currentLocation.name)
                currentLocation = net.requireLocation(partAt)
                val request = requestGuidedTransporter(pool, partAt)
                approachTime = request.approachTime
                approachEndedAt = time
                result = transportBy(request, rideTo)
                partEndedAt = currentLocation.name
                releaseGuidedTransporter(request, pool)
            }
        }

        inner class Intruder : Entity("Intruder") {
            val p: KSLProcess = process {
                onRequestJourneyBeforeIntruding = cart.isOnRequestJourney
                try {
                    driveTo(cart, net.requireLocation("A"))
                } catch (e: IllegalStateException) {
                    intrusion = e
                }
            }
        }

        override fun initialize() {
            halted = false
            result = null
            partEndedAt = null
            cart.attachMovementGate { _, _ -> if (!halted) { halted = true; false } else true }
            activate(Part().p)
            resumeAt?.let { t -> schedule<Nothing>({ sys.resumeHaltedTransporter(cart) }, t) }
            intruderAt?.let { t -> activate(Intruder().p, t) }
            schedule<Nothing>({ movingWhileHalted = sys.numTransportersMoving.value }, 3.0)
            schedule<Nothing>({ movingAfterResume = sys.numTransportersMoving.value }, 6.0)
        }
    }

    private fun run(resumeAt: Double?, reps: Int = 1, partAt: String = "A", rideTo: String = "B", intruderAt: Double? = null): HaltShop {
        val model = Model("HaltDuringRequest", autoCSVReports = false)
        val shop = HaltShop(model, resumeAt, partAt, rideTo, intruderAt)
        model.numberOfReplications = reps
        model.lengthOfReplication = 100.0
        model.simulate()
        return shop
    }

    @Test
    fun aRiderWaitsThroughAHaltAndArrivesWhenTheCartIsResumed() {
        val shop = run(resumeAt = 5.0)
        assertEquals("B", shop.partEndedAt)
        // ten minutes of travel and four halted
        assertEquals(14.0, shop.result!!.rideTime, 1.0e-9)
        assertFalse(shop.cart.isHalted)
        // halted from 1 to 5, and counted as not moving then, and as moving once resumed
        assertEquals(0.0, shop.movingWhileHalted)
        assertEquals(1.0, shop.movingAfterResume)
    }

    @Test
    fun aRiderOfACartNeverResumedWaitsToTheEndAndTheNextReplicationStartsClean() {
        val shop = run(resumeAt = null, reps = 2)
        assertEquals(null, shop.partEndedAt)
        assertEquals(listOf("A", "A"), shop.cartStartedAt)
    }

    @Test
    fun anEntityAwaitingItsPickupWaitsThroughAHalt() {
        // the cart fetches the part from B, is halted after a zone, is resumed at 5, and reaches B at 14
        val shop = run(resumeAt = 5.0, partAt = "B", rideTo = "A")
        assertEquals(14.0, shop.approachEndedAt, 1.0e-9)
        assertEquals(14.0, shop.approachTime, 1.0e-9)
        assertEquals("A", shop.partEndedAt)
    }

    @Test
    fun anotherWaiterCannotTakeOverACartCarryingAnEntity() {
        val shop = run(resumeAt = 5.0, intruderAt = 3.0)
        assertTrue(shop.onRequestJourneyBeforeIntruding)
        val message = shop.intrusion?.message ?: ""
        assertTrue("Cart" in message && "Part" in message && "Intruder" in message, message)
        assertEquals("B", shop.partEndedAt)
    }
}

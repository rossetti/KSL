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
package ksl.modeling.guidedpath.hooks

import ksl.modeling.entity.ProcessModel
import ksl.modeling.guidedpath.GuidedMovementListenerIfc
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.LinkType
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.guidedpath.Zone
import ksl.modeling.guidedpath.rules.StartOfZoneControl
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What is ahead after a reversal, and after a halted transporter is sent to where it stands. */
class HoldersAheadEdgeCasesTest {

    /**
     * A spur A to E, 30 long in zones of 10. A truck 10 long stands at the dead end E and is sent to A, which owes it
     * its own length; Block holds Spur.Zone3, the first zone out, so the truck waits there, and Far holds Spur.Zone1.
     */
    private class Spur(parent: ModelElement) : ProcessModel(parent, "Spur") {
        val network: GuidedPathNetwork = GuidedPathNetwork.builder("Spur")
            .intersection("A", x = 0.0, y = 0.0)
            .intersection("B", x = 100.0, y = 0.0)
            .intersection("E", x = -30.0, y = 0.0)
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0, beginDirection = 0.0)
            .link("Spur", "A", "E", length = 30.0, zoneLength = 10.0, type = LinkType.SPUR, beginDirection = 180.0)
            .build()

        init {
            spatialModel = network
        }

        val system = GuidedPathTransportSystem(this, network, name = "Sys")
        val truck = GuidedTransporter(
            system, TransporterPlacement.At("E"), ConstantRV(10.0), 1,
            StartOfZoneControl(), "Truck", physicalLength = 10.0
        )
        val block = GuidedTransporter(system, TransporterPlacement.OnZone("Spur.Zone3"), ConstantRV(10.0), name = "Block")
        val far = GuidedTransporter(system, TransporterPlacement.OnZone("Spur.Zone1"), ConstantRV(10.0), name = "Far")
        var ahead: List<ksl.modeling.guidedpath.HolderAhead> = emptyList()
        var credit = Double.NaN

        override fun initialize() {
            schedule(this::go, 0.0)
            schedule(this::look, 1.0)
        }

        @Suppress("UNUSED_PARAMETER")
        private fun go(e: ksl.simulation.KSLEvent<Nothing>) {
            truck.sendTo("A")
        }

        @Suppress("UNUSED_PARAMETER")
        private fun look(e: ksl.simulation.KSLEvent<Nothing>) {
            credit = truck.lengthCreditRemaining
            ahead = system.holdersAhead(truck, 100.0)
        }
    }

    @Test
    @DisplayName("A transporter blocked at a dead end measures ahead less the length it is owed")
    fun reversalCreditCountsAhead() {
        val m = Model("SpurAhead", autoCSVReports = false)
        val spur = Spur(m)
        m.numberOfReplications = 1
        m.lengthOfReplication = 10.0
        m.simulate()
        assertEquals(10.0, spur.credit, 1.0e-9, "blocked before its first claim, it is still owed its length")
        assertEquals(listOf("Block", "Far"), spur.ahead.map { it.holder.name })
        // Spur.Zone3 will cost nothing, being covered by the credit, so Spur.Zone2 starts at the leading edge and
        // Spur.Zone1 10 beyond it.
        assertEquals(0.0, spur.ahead[0].distance, 1.0e-9)
        assertEquals(10.0, spur.ahead[1].distance, 1.0e-9)
    }

    @Test
    @DisplayName("A halted transporter sent to the zone it stands on forgets its route and has nothing ahead")
    fun haltedSentToWhereItStandsForgetsItsRoute() {
        var sent: Boolean? = null
        var gap = Double.NaN
        var routeAfter: Any? = "unset"
        lateinit var cart: GuidedTransporter
        GuidedHookShop.run { s ->
            s.cart("Far", TransporterPlacement.OnZone("BC.Zone3"))
            cart = s.cart("Cart", TransporterPlacement.At("A"), listOf("C"))
            var refused = false
            cart.addMovementGate("stop") { _, zone -> if (!refused && zone.name == "B") { refused = true; false } else true }
            cart.attachMovementListener(object : GuidedMovementListenerIfc<GuidedTransporter> {
                override fun halted(vehicle: GuidedTransporter, zone: Zone, gateName: String?) {
                    s.soon {
                        sent = vehicle.sendTo(vehicle.frontZone!!.name)
                        routeAfter = vehicle.currentRoute
                        gap = s.system.distanceToTransporterAhead(vehicle)
                    }
                }
            })
        }
        assertEquals(false, sent, "already there")
        assertFalse(cart.isHalted)
        assertNull(routeAfter, "the abandoned journey's route is forgotten")
        assertEquals(Double.POSITIVE_INFINITY, gap, "an idle transporter has nothing ahead")
    }
}

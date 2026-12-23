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

import ksl.modeling.guidedpath.GuidedMovementListenerIfc
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.Link
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.guidedpath.Zone
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GuidedMovementListenerTest {

    private class Logger(val shop: GuidedHookShop) : GuidedMovementListenerIfc<GuidedTransporter> {
        private fun t() = "%.3f".format(shop.time)
        private fun add(v: GuidedTransporter, s: String) = shop.log.add("${v.name} $s")
        override fun journeyStarted(vehicle: GuidedTransporter, destination: GuidedPathNetwork.Intersection) {
            add(vehicle, "journeyStarted ${destination.name} at ${t()}")
        }
        override fun zoneClaimed(vehicle: GuidedTransporter, zone: Zone, velocity: Double) {
            add(vehicle, "claimed ${zone.name} at $velocity")
        }
        override fun zoneEntered(vehicle: GuidedTransporter, zone: Zone) {
            add(vehicle, "entered ${zone.name}")
        }
        override fun blocked(vehicle: GuidedTransporter, awaitedZone: Zone, awaitedLink: Link?) {
            add(vehicle, "blocked on ${awaitedZone.name} at ${t()}")
        }
        override fun unblocked(vehicle: GuidedTransporter) {
            add(vehicle, "unblocked at ${t()}")
        }
        override fun halted(vehicle: GuidedTransporter, zone: Zone, gateName: String?) {
            add(vehicle, "halted at ${zone.name} by $gateName")
        }
        override fun resumed(vehicle: GuidedTransporter) {
            add(vehicle, "resumed at ${t()}")
        }
        override fun arrived(vehicle: GuidedTransporter) {
            add(vehicle, "arrived at ${t()}")
        }
    }

    @Test
    @DisplayName("A journey tells its start, each claim and entry, and its arrival before the driver wakes")
    fun aJourneyInOrder() {
        val shop = GuidedHookShop.run { s ->
            s.cart("Cart", TransporterPlacement.At("A"), listOf("B")).attachMovementListener(Logger(s))
        }
        assertEquals("Cart journeyStarted B at 0.000", shop.log.first())
        assertEquals("Cart claimed AB.Zone1 at 10.0", shop.log[1])
        assertEquals("Cart entered AB.Zone1", shop.log[2])
        val arrived = shop.log.indexOf("Cart arrived at 10.000")
        assertEquals("Cart driver woke at 10.000 arrived=true", shop.log[arrived + 1])
        assertEquals(shop.log.count { it.contains("claimed") }, shop.log.count { it.contains("entered") })
    }

    @Test
    @DisplayName("Each block is followed by exactly one unblock")
    fun blockThenUnblock() {
        val shop = GuidedHookShop.run { s ->
            s.cart("Lead", TransporterPlacement.OnZone("AB.Zone3"), listOf("C"), start = 20.0)
            s.cart("Tail", TransporterPlacement.At("A"), listOf("B")).attachMovementListener(Logger(s))
        }
        val blocked = shop.log.filter { it.contains("blocked on") && !it.contains("unblocked") }
        assertTrue(blocked.isNotEmpty(), "${shop.log}")
        assertEquals("Tail blocked on AB.Zone3 at 5.000", blocked.first())
        assertEquals(blocked.size, shop.log.count { it.contains("unblocked") })
        assertEquals(listOf(true), shop.outcomes.getValue("Tail"))
    }

    @Test
    @DisplayName("A named gate halts, the listener and the transporter name it, and resuming tells resumed")
    fun gateHaltAndResume() {
        var nameWhileHalted: String? = null
        val shop = GuidedHookShop.run { s ->
            val c = s.cart("Cart", TransporterPlacement.At("A"), listOf("B"))
            c.attachMovementListener(Logger(s))
            c.addMovementGate("light") { _, zone -> zone.name != "AB.Zone2" }
            s.actions.add(20.0 to {
                nameWhileHalted = c.haltingGateName
                c.removeMovementGate("light")
                s.system.resumeHaltedTransporter(c)
            })
        }
        assertEquals("light", nameWhileHalted)
        assertTrue("Cart halted at AB.Zone2 by light" in shop.log, "${shop.log}")
        assertTrue("Cart resumed at 20.000" in shop.log, "${shop.log}")
        assertEquals(listOf(false), shop.outcomes.getValue("Cart"), "the passive driver woke to the halt")
        assertNull(shop.carts[0].haltingGateName)
    }

    @Test
    @DisplayName("A new command to a halted transporter tells resumed, then the new journey")
    fun newCommandToAHaltedTransporter() {
        val shop = GuidedHookShop.run { s ->
            val c = s.cart("Cart", TransporterPlacement.At("A"), listOf("B", "C"))
            c.attachMovementListener(Logger(s))
            var refusedOnce = false
            c.addMovementGate("once") { _, zone ->
                if (!refusedOnce && zone.name == "AB.Zone2") { refusedOnce = true; false } else true
            }
        }
        val i = shop.log.indexOf("Cart halted at AB.Zone2 by once")
        assertTrue(i >= 0, "${shop.log}")
        assertEquals("Cart driver woke at 5.000 arrived=false", shop.log[i + 1])
        assertEquals("Cart resumed at 5.000", shop.log[i + 2])
        assertEquals("Cart journeyStarted C at 5.000", shop.log[i + 3])
        assertEquals(listOf(false, true), shop.outcomes.getValue("Cart"))
    }

    @Test
    @DisplayName("The callback depth is lowered again after a callback throws")
    fun depthIsLoweredAfterAThrow() {
        var after = true
        GuidedHookShop.run { s ->
            val c = s.cart("Cart", TransporterPlacement.At("A"), listOf("B"))
            c.attachMovementListener(object : GuidedMovementListenerIfc<GuidedTransporter> {
                override fun zoneEntered(vehicle: GuidedTransporter, zone: Zone) {
                    if (zone.name == "AB.Zone1") {
                        try {
                            s.system.resumeHaltedTransporter(vehicle)
                        } catch (_: IllegalStateException) {
                        }
                    }
                }
            })
            s.actions.add(7.0 to { after = s.model.isInMovementCallback })
        }
        assertEquals(false, after)
    }

    @Test
    @DisplayName("Attaching a gate with no name uses the default entry, which the named list shows")
    fun attachUsesTheDefaultEntry() {
        GuidedHookShop.run { s ->
            val c = s.cart("Cart", TransporterPlacement.At("A"))
            c.attachMovementGate { _, _ -> true }
            c.addMovementGate("other") { _, _ -> true }
            assertEquals(listOf("default", "other"), c.movementGateNames)
            c.attachMovementGate(null)
            assertEquals(listOf("other"), c.movementGateNames)
            assertThrows<IllegalArgumentException> { c.addMovementGate("") { _, _ -> true } }
        }
    }

    @Test
    @DisplayName("A listener that commands a vehicle or takes zones throws")
    fun listenersMayNotCommand() {
        val e = assertThrows<IllegalStateException> {
            GuidedHookShop.run { s ->
                val c = s.cart("Cart", TransporterPlacement.At("A"), listOf("B"))
                c.attachMovementListener(object : GuidedMovementListenerIfc<GuidedTransporter> {
                    override fun zoneEntered(vehicle: GuidedTransporter, zone: Zone) {
                        s.system.resumeHaltedTransporter(vehicle)
                    }
                })
            }
        }
        assertTrue(e.message!!.contains("Model.isInMovementCallback"), e.message)
        assertThrows<IllegalStateException> {
            GuidedHookShop.run { s ->
                val c = s.cart("Cart", TransporterPlacement.At("A"), listOf("B"))
                c.addMovementGate("g") { v, _ -> s.system.releaseZones(v); true }
            }
        }
    }
}

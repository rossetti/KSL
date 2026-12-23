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

import ksl.modeling.guidedpath.HolderAhead
import ksl.modeling.guidedpath.TransporterPlacement
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HoldersAheadTest {

    @Test
    @DisplayName("What is ahead is measured along the route from the leading edge part way into a zone")
    fun measuredFromTheLeadingEdge() {
        var ahead: List<HolderAhead> = emptyList()
        var near: List<HolderAhead> = listOf()
        var gap = Double.NaN
        var idle = Double.NaN
        GuidedHookShop.run { s ->
            val lead = s.cart("Lead", TransporterPlacement.OnZone("AB.Zone3"))
            val tail = s.cart("Tail", TransporterPlacement.At("A"), listOf("C"))
            s.actions.add(1.25 to {
                ahead = s.system.holdersAhead(tail, 1000.0)
                near = s.system.transportersAhead(tail, 30.0)
                gap = s.system.distanceToTransporterAhead(tail)
                idle = s.system.distanceToTransporterAhead(lead)
            })
        }
        assertEquals(1, ahead.size)
        assertEquals("Lead", ahead[0].holder.name)
        assertEquals("AB.Zone3", ahead[0].zone.name)
        assertEquals(50.0 - 12.5, ahead[0].distance, 1.0e-9)
        assertEquals("Lead", ahead[0].transporter?.name)
        assertTrue(near.isEmpty(), "Lead is beyond 30")
        assertEquals(37.5, gap, 1.0e-9)
        assertEquals(Double.POSITIVE_INFINITY, idle, "an idle transporter has no route and nothing ahead")
    }

    @Test
    @DisplayName("A standing, blocked transporter measures from the end of its front zone")
    fun blockedMeasuresFromItsFrontZone() {
        var gap = Double.NaN
        GuidedHookShop.run { s ->
            s.cart("Lead", TransporterPlacement.OnZone("AB.Zone3"))
            val tail = s.cart("Tail", TransporterPlacement.At("A"), listOf("C"))
            s.actions.add(30.0 to { gap = s.system.distanceToTransporterAhead(tail) })
        }
        assertEquals(0.0, gap, 1.0e-9)
    }

    @Test
    @DisplayName("A negative or NaN distance is refused")
    fun badDistanceIsRefused() {
        GuidedHookShop.run { s ->
            val c = s.cart("Cart", TransporterPlacement.At("A"))
            assertThrows<IllegalArgumentException> { s.system.holdersAhead(c, -1.0) }
            assertThrows<IllegalArgumentException> { s.system.holdersAhead(c, Double.NaN) }
        }
    }
}

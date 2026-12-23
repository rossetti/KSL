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

import ksl.modeling.guidedpath.GuidedStep
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.guidedpath.VelocitySampling
import ksl.modeling.spatial.SpeedPolicyIfc
import ksl.utilities.random.rvariable.UniformRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GuidedSpeedPolicyTest {

    /** Half speed on the last two zones of AB. */
    private val slowNearB = SpeedPolicyIfc<GuidedStep<GuidedTransporter>> { s ->
        if (s.zone.name == "AB.Zone3" || s.zone.name == "AB.Zone4") s.sampledVelocity / 2.0 else s.sampledVelocity
    }

    @Test
    @DisplayName("A speed policy sets each claimed zone's velocity, and the journey takes the time it implies")
    fun policySetsZoneVelocity() {
        val shop = GuidedHookShop.run { s ->
            s.cart("Cart", TransporterPlacement.At("A"), listOf("B")).speedPolicy = slowNearB
        }
        assertEquals(50.0 / 10.0 + 50.0 / 5.0, shop.finishedAt.getValue("Cart"), 1.0e-9)
    }

    @Test
    @DisplayName("The policy is told each claimed zone, the route and the draw")
    fun policyIsToldTheZone() {
        val steps = mutableListOf<GuidedStep<GuidedTransporter>>()
        val nextIsTheZone = mutableListOf<Boolean>()
        GuidedHookShop.run { s ->
            s.cart("Cart", TransporterPlacement.At("A"), listOf("B")).speedPolicy =
                SpeedPolicyIfc { st -> steps.add(st); nextIsTheZone.add(st.route.nextZone === st.zone); st.sampledVelocity }
        }
        assertEquals(listOf("AB.Zone1", "AB.Zone2", "AB.Zone3", "AB.Zone4"), steps.map { it.zone.name }.take(4))
        assertTrue(steps.all { it.sampledVelocity == 10.0 }, "$steps")
        assertTrue(steps.all { it.route.destination.name == "B" }, steps.map { it.route.destination.name }.toString())
        assertTrue(nextIsTheZone.all { it }, "while the policy runs, the route's next zone is the one claimed")
    }

    @Test
    @DisplayName("Under per-zone sampling the policy sees each zone's draw, and its answers never feed the next draw")
    fun perZoneSeesEachDraw() {
        val sampled = mutableListOf<Double>()
        GuidedHookShop.run { s ->
            s.cart("Cart", TransporterPlacement.At("A"), listOf("B"), velocity = UniformRV(5.0, 15.0, 7)).apply {
                velocitySampling = VelocitySampling.PER_ZONE
                speedPolicy = SpeedPolicyIfc { st -> sampled.add(st.sampledVelocity); 1.0 }
            }
        }
        val rv = UniformRV(5.0, 15.0, 7).also { it.resetStartStream() }
        assertEquals(List(sampled.size) { rv.value }, sampled)
    }

    @Test
    @DisplayName("Under per-move sampling every zone is told the move's draw, not the policy's last answer")
    fun perMoveKeepsTheDraw() {
        val sampled = mutableListOf<Double>()
        GuidedHookShop.run { s ->
            s.cart("Cart", TransporterPlacement.At("A"), listOf("B"), velocity = UniformRV(5.0, 15.0, 7)).speedPolicy =
                SpeedPolicyIfc { st -> sampled.add(st.sampledVelocity); 1.0 }
        }
        assertTrue(sampled.size >= 4 && sampled.distinct().size == 1, "$sampled")
    }

    @Test
    @DisplayName("Current velocity reports the zone's velocity, nominal velocity the vehicle's own")
    fun currentAndNominal() {
        var current = Double.NaN
        var nominal = Double.NaN
        GuidedHookShop.run { s ->
            val c = s.cart("Cart", TransporterPlacement.At("A"), listOf("B"))
            c.speedPolicy = slowNearB
            s.actions.add(8.0 to { current = c.currentVelocity; nominal = c.nominalVelocity })
        }
        assertEquals(5.0, current, 1.0e-12)
        assertEquals(10.0, nominal, 1.0e-12)
    }

    @Test
    @DisplayName("A policy answering a velocity that is not positive and finite throws")
    fun invalidAnswerThrows() {
        for (bad in listOf(0.0, -2.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            val e = assertThrows<IllegalStateException> {
                GuidedHookShop.run { s ->
                    s.cart("Cart", TransporterPlacement.At("A"), listOf("B")).speedPolicy = SpeedPolicyIfc { bad }
                }
            }
            assertTrue(e.message!!.contains("speed policy"), e.message)
        }
    }
}

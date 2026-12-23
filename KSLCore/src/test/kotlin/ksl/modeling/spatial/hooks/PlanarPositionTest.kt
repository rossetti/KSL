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
package ksl.modeling.spatial.hooks

import ksl.animation.AnimationEvent
import ksl.modeling.spatial.MovePurpose
import ksl.modeling.spatial.PlanarPosition
import ksl.utilities.random.rvariable.UniformRV
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanarPositionTest {

    @Test
    @DisplayName("The exact position is interpolated within a step, and is the step's end at its boundary")
    fun interpolatedWithinAStep() {
        val seen = mutableMapOf<Double, PlanarPosition>()
        FreePathHookYard.run { y ->
            for (t in listOf(0.0, 2.5, 3.0, 9.99, 50.0)) y.actions.add(t to { seen[t] = y.cart.planarPositionNow })
        }
        assertEquals(0.0, seen.getValue(0.0).x, 1.0e-9)
        assertEquals(25.0, seen.getValue(2.5).x, 1.0e-9)
        assertEquals(30.0, seen.getValue(3.0).x, 1.0e-9)
        assertEquals(99.9, seen.getValue(9.99).x, 1.0e-9)
        assertEquals(100.0, seen.getValue(50.0).x, 1.0e-9)
        assertTrue(seen.values.all { it.y == 0.0 })
    }

    @Test
    @DisplayName("A halted resource reads where it stopped")
    fun haltedReadsWhereItStopped() {
        var at: PlanarPosition? = null
        FreePathHookYard.run { y ->
            y.actions.add(3.5 to { y.cart.halt() })
            y.actions.add(10.0 to { at = y.cart.planarPositionNow })
        }
        assertEquals(35.0, at!!.x, 1.0e-9)
    }

    @Test
    @DisplayName("Destination and travelling report the journey under way")
    fun destinationAndTravelling() {
        val seen = mutableListOf<Pair<String?, Boolean>>()
        FreePathHookYard.run { y ->
            for (t in listOf(5.0, 50.0)) y.actions.add(t to { seen.add(y.cart.destination?.name to y.cart.isTravelling) })
        }
        assertEquals(listOf<Pair<String?, Boolean>>("B" to true, null to false), seen)
    }

    @Test
    @DisplayName("A per-move journey redirected away and back within one step is drawn where it is")
    fun redirectAwayAndBackIsDrawnWhereItIs() {
        val sink = RecordingSink()
        val checks = mutableListOf<Pair<PlanarPosition, Double>>()
        val yard = FreePathHookYard.run(velocity = UniformRV(5.0, 15.0, 7), sink = sink) { y ->
            y.actions.add(0.2 to { y.cart.beginTravelTo(y.c, MovePurpose.SERVICE, y.driver) })
            y.actions.add(0.3 to { y.cart.beginTravelTo(y.b, MovePurpose.SERVICE, y.driver) })
            for (t in listOf(2.0, 4.0, 6.0)) y.actions.add(t to { checks.add(y.cart.planarPositionNow to y.time) })
        }
        assertTrue(yard.outcomes.all { it })
        val moves = sink.moves("Cart")
        for ((exact, t) in checks) {
            val m = moves.last { it.simTime <= t + 1.0e-12 }
            val f = ((t - m.simTime) / m.duration).coerceIn(0.0, 1.0)
            val drawnX = m.fromX + (m.toX - m.fromX) * f
            assertEquals(exact.x, drawnX, 1.0e-6, "at $t the trace draws the cart where it is")
        }
    }

    @Test
    @DisplayName("No movement event names a point the clockwork placed part way along a leg")
    fun noStartNameIsAPlacedPoint() {
        val sink = RecordingSink()
        FreePathHookYard.run(sink = sink) { y ->
            y.trips = listOf(y.b, y.c)
            y.actions.add(2.5 to { y.cart.beginTravelTo(y.c, MovePurpose.SERVICE, y.driver) })
            y.actions.add(4.5 to { y.cart.halt() })
            y.actions.add(6.0 to { y.cart.resumeHalted() })
        }
        val names = sink.events.filterIsInstance<AnimationEvent.SpatialElementMoved>()
            .flatMap { listOf(it.fromLocationName, it.toLocationName) }
        assertTrue(names.all { it == null || it in setOf("A", "B", "C") }, "$names")
        assertTrue(sink.moves("Cart").drop(1).all { it.fromLocationName == null }, "redirected and resumed legs start part way")
    }

    @Test
    @DisplayName("An idle resource reads its current location")
    fun idleReadsCurrentLocation() {
        val yard = FreePathHookYard.run { y -> y.trips = emptyList() }
        assertEquals(0.0, yard.cart.planarPositionNow.x)
        assertFalse(yard.cart.isTravelling)
        assertNull(yard.cart.destination)
    }
}

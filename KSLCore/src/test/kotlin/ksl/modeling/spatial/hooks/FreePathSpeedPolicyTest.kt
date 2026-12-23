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

import ksl.modeling.spatial.FreePathStep
import ksl.modeling.spatial.FreePathVelocitySampling
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.SpeedPolicyIfc
import ksl.utilities.random.rvariable.UniformRV
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.assertThrows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FreePathSpeedPolicyTest {

    /** Half speed from x = 50 on. */
    private val halfSpeedPastFifty = SpeedPolicyIfc<FreePathStep<MovableResource>> { step ->
        if (step.from.x >= 50.0 - 1.0e-9) step.sampledVelocity / 2.0 else step.sampledVelocity
    }

    @Test
    @DisplayName("A speed policy sets each step's velocity, and the operating time follows it")
    fun policySetsEachStepsVelocity() {
        val yard = FreePathHookYard.run { it.cart.speedPolicy = halfSpeedPastFifty }
        assertEquals(50.0 / 10.0 + 50.0 / 5.0, yard.elapsed, 1.0e-9)
        assertEquals(yard.elapsed, yard.cart.operatingTime, 1.0e-9)
    }

    @Test
    @DisplayName("The policy is told each step's place, length, remaining distance and the draw")
    fun policyIsToldTheStep() {
        val steps = mutableListOf<FreePathStep<MovableResource>>()
        FreePathHookYard.run { y ->
            y.cart.speedPolicy = SpeedPolicyIfc { s -> steps.add(s); 5.0 }
        }
        assertEquals(10, steps.size)
        assertTrue(steps.all { it.sampledVelocity == 10.0 && it.stepLength == 10.0 && it.legEnd.name == "B" })
        assertEquals((10 downTo 1).map { it * 10.0 }, steps.map { it.remainingOnLeg })
        assertEquals("A", steps.first().from.name)
    }

    @Test
    @DisplayName("Under per-move sampling each step is told the journey's own draw, not the policy's last answer")
    fun perMoveKeepsTheJourneysDraw() {
        val sampled = mutableListOf<Double>()
        FreePathHookYard.run(velocity = UniformRV(5.0, 15.0, 7)) { y ->
            y.cart.speedPolicy = SpeedPolicyIfc { s -> sampled.add(s.sampledVelocity); 1.0 }
        }
        val rv = UniformRV(5.0, 15.0, 7).also { it.resetStartStream() }
        val first = rv.value
        assertTrue(sampled.isNotEmpty())
        assertTrue(sampled.all { it == first })
    }

    @Test
    @DisplayName("Under per-step sampling the policy sees a fresh draw each step")
    fun perStepSeesEachDraw() {
        val sampled = mutableListOf<Double>()
        FreePathHookYard.run(velocity = UniformRV(5.0, 15.0, 7), sampling = FreePathVelocitySampling.PER_STEP) { y ->
            y.cart.speedPolicy = SpeedPolicyIfc { s -> sampled.add(s.sampledVelocity); s.sampledVelocity }
        }
        val rv = UniformRV(5.0, 15.0, 7).also { it.resetStartStream() }
        assertEquals(List(10) { rv.value }, sampled)
    }

    @Test
    @DisplayName("Current velocity reports the policy's answer while moving, nominal velocity the vehicle's own")
    fun currentAndNominalVelocity() {
        var current = Double.NaN
        var nominal = Double.NaN
        FreePathHookYard.run { y ->
            y.cart.speedPolicy = halfSpeedPastFifty
            y.actions.add(8.0 to { current = y.cart.currentVelocity; nominal = y.cart.nominalVelocity })
        }
        assertEquals(5.0, current, 1.0e-12)
        assertEquals(10.0, nominal, 1.0e-12)
    }

    @Test
    @DisplayName("Without a policy, current and nominal velocity agree")
    fun withoutAPolicyTheVelocitiesAgree() {
        val pairs = mutableListOf<Pair<Double, Double>>()
        FreePathHookYard.run(velocity = UniformRV(5.0, 15.0, 7)) { y ->
            for (t in listOf(0.0, 1.5, 4.0, 30.0)) y.actions.add(t to { pairs.add(y.cart.currentVelocity to y.cart.nominalVelocity) })
        }
        assertTrue(pairs.all { it.first == it.second }, "$pairs")
    }

    @Test
    @DisplayName("A policy answering a velocity that is not positive and finite throws")
    fun invalidAnswerThrows() {
        for (bad in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            val e = assertThrows<IllegalStateException> {
                FreePathHookYard.run { it.cart.speedPolicy = SpeedPolicyIfc { bad } }
            }
            assertTrue(e.message!!.contains("speed policy"), e.message)
        }
    }

    @Test
    @DisplayName("Setting the policy back to null restores the draw")
    fun nullPolicyRestoresTheDraw() {
        val yard = FreePathHookYard.run { y ->
            y.cart.speedPolicy = SpeedPolicyIfc { 1.0 }
            y.cart.speedPolicy = null
        }
        assertNull(yard.cart.speedPolicy)
        assertEquals(10.0, yard.elapsed, 1.0e-9)
    }

    @Test
    @DisplayName("A change of speed part way along a leg emits a movement from where the step starts, with no start name")
    fun speedChangeEmitsAMovement() {
        val sink = RecordingSink()
        FreePathHookYard.run(sink = sink) { it.cart.speedPolicy = halfSpeedPastFifty }
        val moves = sink.moves("Cart")
        assertEquals(2, moves.size, "the leg, and the rest of it at the new speed")
        assertEquals("A", moves[0].fromLocationName)
        assertEquals(10.0, moves[0].velocity, 1.0e-12)
        val change = moves[1]
        assertEquals(5.0, change.simTime, 1.0e-9)
        assertNull(change.fromLocationName, "a point the clockwork placed has no name in the trace")
        assertEquals(50.0, change.fromX, 1.0e-9)
        assertEquals(5.0, change.velocity, 1.0e-12)
        assertEquals(10.0, change.duration, 1.0e-9)
        assertEquals("B", change.toLocationName)
    }

    @Test
    @DisplayName("Without a policy, a per-move journey emits one movement per leg")
    fun noPolicyOneMovementPerLeg() {
        val sink = RecordingSink()
        FreePathHookYard.run(sink = sink)
        assertEquals(1, sink.moves("Cart").size)
    }
}

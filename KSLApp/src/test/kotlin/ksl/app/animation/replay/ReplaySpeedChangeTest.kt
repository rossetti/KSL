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
package ksl.app.animation.replay

import ksl.animation.AnimationCapture
import ksl.animation.TraceFileReader
import ksl.app.animation.io.AnimationSource
import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.FreePathStep
import ksl.modeling.spatial.MovableResource
import ksl.modeling.spatial.SpeedPolicyIfc
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import org.junit.jupiter.api.DisplayName
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReplaySpeedChangeTest {

    /** A cart driven from A (0,0) to B (100,0) at 10, steps of 10, at half speed from x = 50; sampled every 1.5. */
    private class Yard(parent: ModelElement) : ProcessModel(parent, "Yard") {
        val plane = Euclidean2DPlane()

        init {
            spatialModel = plane
        }

        val a = plane.Point(0.0, 0.0, "A")
        val b = plane.Point(100.0, 0.0, "B")
        val cart = MovableResource(this, a, ConstantRV(10.0), name = "Cart", stepSize = 10.0).also {
            it.speedPolicy = SpeedPolicyIfc<FreePathStep<MovableResource>> { s ->
                if (s.from.x >= 50.0 - 1.0e-9) s.sampledVelocity / 2.0 else s.sampledVelocity
            }
        }
        val samples = mutableListOf<Pair<Double, Double>>()

        inner class Driver : Entity("Driver") {
            val p = process { driveTo(cart, b) }
        }

        override fun initialize() {
            activate(Driver().p)
            for (i in 1..12) schedule(this::sample, i * 1.5)
        }

        @Suppress("UNUSED_PARAMETER")
        private fun sample(e: KSLEvent<Nothing>) {
            samples.add(time to cart.planarPositionNow.x)
        }
    }

    @Test
    @DisplayName("A mid-leg speed change replays where the vehicle was, and lays out only the model's locations")
    fun speedChangeReplaysWhereTheVehicleWas() {
        val model = Model("ReplaySpeedChange", autoCSVReports = false)
        val yard = Yard(model)
        model.numberOfReplications = 1
        model.lengthOfReplication = 30.0
        val file = Files.createTempFile("speed-change", ".atf")
        try {
            val capture = AnimationCapture.toFile(model, file)
            model.simulate()
            capture.close()
            val (header, events) = TraceFileReader.readAll(file)
            val source = AnimationSource(null, header, events)
            val replay = ReplayModel.build(source)
            assertEquals(12, yard.samples.size)
            for ((t, x) in yard.samples) {
                val drawn = replay.spatialElementPositionAt("Cart", t)
                assertEquals(x, drawn!!.x, 1.0e-6, "at $t the replay draws the cart where it was")
            }
            val names = model.buildAutoLayout(source).locations.map { it.locationName }
            assertTrue(names.all { it == "A" || it == "B" }, "$names")
        } finally {
            Files.deleteIfExists(file)
        }
    }
}

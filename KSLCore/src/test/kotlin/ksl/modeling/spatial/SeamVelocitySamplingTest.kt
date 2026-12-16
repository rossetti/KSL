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

package ksl.modeling.spatial

import ksl.animation.AnimationCapture
import ksl.animation.AnimationEvent
import ksl.animation.JsonLinesAnimationOutput
import ksl.modeling.entity.ProcessModel
import ksl.modeling.fleet.FreePathFleet
import ksl.modeling.fleet.FreePathVehicle
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.UniformRV
import java.io.StringWriter
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A journey through the movement seam keeps one velocity per step, draws it once per journey by
 * default and once per step on request, and reading a vehicle's velocity draws nothing it would not
 * use.
 */
class SeamVelocitySamplingTest {

    /** One cart on a plane, velocity Uniform(5, 15) on stream 7, steps of 10, driven A to B, 100 ft. */
    private class SeamYard(
        parent: ModelElement,
        sampling: FreePathVelocitySampling = FreePathVelocitySampling.PER_MOVE,
        private val readsBefore: Int = 0,
        private val readTimes: List<Double> = emptyList(),
        private val haltAt: Double? = null
    ) : ProcessModel(parent, "Yard") {
        val plane = Euclidean2DPlane()

        init {
            spatialModel = plane
        }

        val a = plane.Point(0.0, 0.0, "A")
        val b = plane.Point(100.0, 0.0, "B")
        val cart = MovableResource(this, a, UniformRV(5.0, 15.0, 7), name = "Cart", stepSize = 10.0)
        var elapsed = Double.NaN
        val reads = mutableListOf<Double>()

        init {
            cart.velocitySampling = sampling
        }

        inner class Driver : Entity("Driver") {
            val p = process {
                repeat(readsBefore) { reads.add(cart.currentVelocity) }
                val t0 = time
                driveTo(cart, b)
                elapsed = time - t0
            }
        }

        override fun initialize() {
            activate(Driver().p)
            for (t in readTimes) schedule(this::read, t)
            haltAt?.let { schedule(this::stop, it) }
        }

        @Suppress("UNUSED_PARAMETER")
        private fun read(e: KSLEvent<Nothing>) {
            reads.add(cart.currentVelocity)
        }

        @Suppress("UNUSED_PARAMETER")
        private fun stop(e: KSLEvent<Nothing>) {
            cart.halt()
        }
    }

    private fun run(
        sampling: FreePathVelocitySampling = FreePathVelocitySampling.PER_MOVE,
        readsBefore: Int = 0,
        readTimes: List<Double> = emptyList(),
        haltAt: Double? = null,
        trace: StringWriter? = null
    ): SeamYard {
        val model = Model("SeamVelocity", autoCSVReports = false)
        val yard = SeamYard(model, sampling, readsBefore, readTimes, haltAt)
        model.numberOfReplications = 1
        model.lengthOfReplication = 100.0
        if (trace == null) model.simulate()
        else AnimationCapture(model, JsonLinesAnimationOutput(trace)).use { model.simulate() }
        return yard
    }

    private fun draws(n: Int, stream: Int = 7): List<Double> {
        val rv = UniformRV(5.0, 15.0, stream)
        rv.resetStartStream()
        return List(n) { rv.value }
    }

    @Test
    fun aJourneyUsesOneVelocityAndOperatingTimeEqualsElapsedTime() {
        val yard = run()
        assertEquals(100.0 / draws(1)[0], yard.elapsed, 1.0e-9)
        assertEquals(yard.elapsed, yard.cart.operatingTime, 1.0e-9)
    }

    @Test
    fun perStepSamplingUsesOneDrawPerStep() {
        val yard = run(FreePathVelocitySampling.PER_STEP)
        assertEquals(draws(10).sumOf { 10.0 / it }, yard.elapsed, 1.0e-9)
        assertEquals(yard.elapsed, yard.cart.operatingTime, 1.0e-9)
    }

    @Test
    fun readingTheVelocityBeforeAndDuringTheJourneyDrawsNothing() {
        val first = draws(1)[0]
        val yard = run(readsBefore = 5, readTimes = listOf(1.0, 2.0, 3.0, 4.0))
        assertEquals(List(9) { first }, yard.reads)
        assertEquals(100.0 / first, yard.elapsed, 1.0e-9)
    }

    @Test
    fun aHaltPartWayThroughAStepCreditsTheKeptVelocity() {
        val first = draws(1)[0]
        val yard = run(haltAt = 3.0)
        assertEquals(3.0 * first, yard.cart.distanceTravelled, 1.0e-9)
        assertEquals(3.0 * first, yard.cart.positionNow.x, 1.0e-9)
        assertEquals(3.0, yard.cart.operatingTime, 1.0e-9)
        // a halted journey keeps its velocity
        assertEquals(first, yard.cart.currentVelocity, 0.0)
    }

    @Test
    fun theTracedLegIsDrawnAtTheJourneysVelocity() {
        val text = StringWriter()
        run(trace = text)
        val events = text.toString().lines().drop(1).filter { it.isNotBlank() }
            .map { AnimationEvent.decodeFromLine(it) }
        val legs = events.filterIsInstance<AnimationEvent.SpatialElementMoved>()
        assertEquals(listOf(draws(1)[0]), legs.map { it.velocity })
        // the leg says when the cart arrives, and it arrives then
        val arrived = events.filterIsInstance<AnimationEvent.SpatialElementMoveCompleted>().single()
        assertEquals(legs.single().arrivalTime, arrived.simTime, 1.0e-9)
    }

    /** Five trips back and forth over 100 ft, by a guided cart or by a free-path twin, on stream 5. */
    private class Twin(parent: ModelElement, guided: Boolean) : ProcessModel(parent, "Trips") {
        val tripTimes = mutableListOf<Double>()
        private val net = GuidedPathNetwork.builder("AB")
            .intersection("A", x = 0.0, y = 0.0).intersection("B", x = 100.0, y = 0.0)
            .link("AB", "A", "B", length = 100.0, zoneLength = 10.0)
            .link("BA", "B", "A", length = 100.0, zoneLength = 10.0)
            .build()
        private val plane = Euclidean2DPlane()

        init {
            spatialModel = if (guided) net else plane
        }

        private val places = mapOf("A" to plane.Point(0.0, 0.0, "A"), "B" to plane.Point(100.0, 0.0, "B"))
        private val vehicle: VehicleMovementIfc =
            if (guided) {
                val sys = GuidedPathTransportSystem(this, net, name = "Sys")
                GuidedTransporter(sys, TransporterPlacement.At("A"), UniformRV(5.0, 15.0, 5), name = "Cart")
            } else {
                MovableResource(this, places.getValue("A"), UniformRV(5.0, 15.0, 5), name = "Cart", stepSize = 10.0)
            }

        private fun place(n: String): LocationIfc =
            if (vehicle is GuidedTransporter) net.requireLocation(n) else places.getValue(n)

        inner class Driver : Entity("Driver") {
            val p = process {
                for (to in listOf("B", "A", "B", "A", "B")) {
                    val t0 = time
                    driveTo(vehicle, place(to))
                    tripTimes.add(time - t0)
                }
            }
        }

        override fun initialize() {
            activate(Driver().p)
        }
    }

    private fun twin(guided: Boolean): List<Double> {
        val model = Model("Twin", autoCSVReports = false)
        val t = Twin(model, guided)
        model.numberOfReplications = 1
        model.lengthOfReplication = 1000.0
        model.simulate()
        return t.tripTimes
    }

    @Test
    fun aGuidedCartAndItsFreePathTwinDrawTheSameVelocities() {
        val guided = twin(true)
        val free = twin(false)
        assertEquals(5, guided.size)
        assertEquals(5, free.size)
        for ((g, f) in guided.zip(free)) assertEquals(g, f, 1.0e-9)
        for ((f, v) in free.zip(draws(5, stream = 5))) assertEquals(100.0 / v, f, 1.0e-9)
    }

    @Test
    fun aFreePathVehiclesNominalVelocityIsItsNextMovesVelocity() {
        val model = Model("Nominal", autoCSVReports = false)
        val plane = Euclidean2DPlane()
        model.spatialModel = plane
        val places = listOf(plane.Point(0.0, 0.0, "A"), plane.Point(100.0, 0.0, "B"))
        val fleet = FreePathFleet(model, plane, places, name = "Fleet")
        val v = FreePathVehicle(fleet, "A", UniformRV(5.0, 15.0, 7), name = "V", stepSize = 10.0)
        val reads = List(3) { v.nominalVelocity }
        assertEquals(List(3) { draws(1)[0] }, reads)
        assertEquals(v.resource.currentVelocity, v.nominalVelocity, 0.0)
    }
}

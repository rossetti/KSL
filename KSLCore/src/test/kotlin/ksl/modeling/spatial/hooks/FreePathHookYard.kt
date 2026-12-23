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
import ksl.animation.AnimationSink
import ksl.modeling.entity.ProcessModel
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.modeling.spatial.FreePathVelocitySampling
import ksl.modeling.spatial.LocationIfc
import ksl.modeling.spatial.MovableResource
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.RVariableIfc

/** Keeps every animation event, in order. */
internal class RecordingSink : AnimationSink {
    val events = mutableListOf<AnimationEvent>()
    override val isActive: Boolean = true
    override fun emit(event: AnimationEvent) {
        events.add(event)
    }

    fun moves(name: String) = events.filterIsInstance<AnimationEvent.SpatialElementMoved>().filter { it.name == name }
}

/**
 * One cart on a plane, at velocity 10 unless told otherwise, steps of 10, driven by an entity through each place of
 * [trips] in turn. A(0,0), B(100,0) and C(0,100). [actions] run at their times, as events.
 */
internal class FreePathHookYard(
    parent: ModelElement,
    velocity: RVariableIfc = ConstantRV(10.0),
    sampling: FreePathVelocitySampling = FreePathVelocitySampling.PER_MOVE,
    stepSize: Double = 10.0
) : ProcessModel(parent, "Yard") {
    val plane = Euclidean2DPlane()

    init {
        spatialModel = plane
    }

    val a = plane.Point(0.0, 0.0, "A")
    val b = plane.Point(100.0, 0.0, "B")
    val c = plane.Point(0.0, 100.0, "C")
    val cart = MovableResource(this, a, velocity, name = "Cart", stepSize = stepSize)

    init {
        cart.velocitySampling = sampling
    }

    var trips: List<LocationIfc> = listOf(b)
    val actions = mutableListOf<Pair<Double, () -> Unit>>()

    /** What happened, in order: listener calls and the driver's wake-ups. */
    val log = mutableListOf<String>()
    val outcomes = mutableListOf<Boolean>()
    var elapsed = Double.NaN

    inner class Driver : Entity("Driver") {
        val p = process {
            val t0 = time
            for (place in trips) {
                val arrived = driveTo(cart, place)
                outcomes.add(arrived)
                log.add("driver woke at ${"%.3f".format(time)} arrived=$arrived")
            }
            elapsed = time - t0
        }
    }

    /** The entity driving the cart this replication. */
    lateinit var driver: Driver

    override fun initialize() {
        driver = Driver()
        activate(driver.p)
        actions.forEachIndexed { i, (t, _) -> schedule(this::fire, t, message = i) }
    }

    private val mySoon = mutableListOf<() -> Unit>()

    /** Runs [action] in an event scheduled now, with no delay: how a callback acts on a vehicle. */
    fun soon(action: () -> Unit) {
        mySoon.add(action)
        schedule(this::runSoon, 0.0, message = mySoon.size - 1)
    }

    private fun runSoon(e: KSLEvent<Int>) {
        mySoon[e.message!!]()
    }

    private fun fire(e: KSLEvent<Int>) {
        actions[e.message!!].second()
    }

    companion object {
        /** Builds a yard with [configure], runs one replication of [length], and returns the yard. */
        fun run(
            velocity: RVariableIfc = ConstantRV(10.0),
            sampling: FreePathVelocitySampling = FreePathVelocitySampling.PER_MOVE,
            length: Double = 200.0,
            sink: RecordingSink? = null,
            configure: (FreePathHookYard) -> Unit = {}
        ): FreePathHookYard {
            val model = Model("FreePathHooks", autoCSVReports = false)
            val yard = FreePathHookYard(model, velocity, sampling)
            configure(yard)
            if (sink != null) model.animationSink = sink
            model.numberOfReplications = 1
            model.lengthOfReplication = length
            model.simulate()
            return yard
        }
    }
}

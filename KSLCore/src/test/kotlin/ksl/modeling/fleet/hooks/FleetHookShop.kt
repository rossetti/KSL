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
package ksl.modeling.fleet.hooks

import ksl.animation.AnimationEvent
import ksl.animation.AnimationSink
import ksl.modeling.agv.AgvSystem
import ksl.modeling.agv.AgvVehicle
import ksl.modeling.entity.ProcessModel
import ksl.modeling.fleet.Battery
import ksl.modeling.fleet.FleetSystem
import ksl.modeling.fleet.FleetVehicle
import ksl.modeling.fleet.FreePathFleet
import ksl.modeling.fleet.FreePathVehicle
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.modeling.spatial.Euclidean2DPlane
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV

/** Keeps the fleet state events, in order. */
internal class StateSink : AnimationSink {
    val states = mutableListOf<Pair<Double, String>>()
    override val isActive: Boolean = true
    override fun emit(event: AnimationEvent) {
        if (event is AnimationEvent.FleetVehicleStateChanged) states.add(event.simTime to event.state)
    }
}

/**
 * One fleet vehicle and one load, carried from the first place to the last: on a free path from Depot (0,0) to Press
 * (100,0), or on a one-way guide path A to B to C, each link 100 long in zones of 25. The vehicle travels at 10 and
 * starts where the load waits. [actions] run at their times, as events.
 */
internal class FleetHookShop(parent: ModelElement, guided: Boolean, battery: Battery? = null) : ProcessModel(parent, "Shop") {

    private val plane = Euclidean2DPlane()
    private val network: GuidedPathNetwork = GuidedPathNetwork.builder("Line")
        .link("AB", "A", "B", length = 100.0, zoneLength = 25.0, beginDirection = 0.0)
        .link("BC", "B", "C", length = 100.0, zoneLength = 25.0, beginDirection = 0.0)
        .build()
    private val from: String
    private val to: String
    val fleet: FleetSystem
    val vehicle: FleetVehicle

    init {
        if (guided) {
            spatialModel = network
            val agv = AgvSystem(this, network, name = "Fleet")
            fleet = agv
            vehicle = AgvVehicle(agv, TransporterPlacement.At("A"), ConstantRV(10.0), name = "Van", battery = battery)
            from = "A"
            to = "C"
        } else {
            spatialModel = plane
            val places = listOf(plane.Point(0.0, 0.0, "Depot"), plane.Point(100.0, 0.0, "Press"))
            val f = FreePathFleet(this, plane, places, name = "Fleet")
            fleet = f
            vehicle = FreePathVehicle(f, "Depot", ConstantRV(10.0), name = "Van", stepSize = 5.0, battery = battery)
            from = "Depot"
            to = "Press"
        }
    }

    val actions = mutableListOf<Pair<Double, () -> Unit>>()
    var deliveredAt = Double.NaN

    inner class Load : Entity("Load") {
        val p = process {
            currentLocation = fleet.space.requireLocation(from)
            transportByFleet(fleet, to, origin = from)
            deliveredAt = time
        }
    }

    override fun initialize() {
        activate(Load().p)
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
        fun run(guided: Boolean, sink: AnimationSink? = null, battery: Battery? = null, configure: (FleetHookShop) -> Unit): FleetHookShop {
            val model = Model(if (guided) "AgvHooks" else "FreePathFleetHooks", autoCSVReports = false)
            val shop = FleetHookShop(model, guided, battery)
            configure(shop)
            if (sink != null) model.animationSink = sink
            model.numberOfReplications = 1
            model.lengthOfReplication = 200.0
            model.simulate()
            return shop
        }
    }
}

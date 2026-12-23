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
import ksl.modeling.guidedpath.GuidedPathNetwork
import ksl.modeling.guidedpath.GuidedPathTransportSystem
import ksl.modeling.guidedpath.GuidedTransporter
import ksl.modeling.guidedpath.TransporterPlacement
import ksl.simulation.KSLEvent
import ksl.simulation.Model
import ksl.simulation.ModelElement
import ksl.utilities.random.rvariable.ConstantRV
import ksl.utilities.random.rvariable.RVariableIfc

/**
 * A one-way line A to B to C, each link 100 long in zones of 25. Each cart is placed, waits its start delay, then
 * drives through its trips; [actions] run at their times, as events.
 */
internal class GuidedHookShop(parent: ModelElement) : ProcessModel(parent, "Shop") {

    val network: GuidedPathNetwork = GuidedPathNetwork.builder("Line")
        .link("AB", "A", "B", length = 100.0, zoneLength = 25.0, beginDirection = 0.0)
        .link("BC", "B", "C", length = 100.0, zoneLength = 25.0, beginDirection = 0.0)
        .build()

    init {
        spatialModel = network
    }

    val system = GuidedPathTransportSystem(this, network, name = "Sys")

    class Plan(val placement: TransporterPlacement, val start: Double, val trips: List<String>)

    private val plans = mutableListOf<Plan>()
    val carts = mutableListOf<GuidedTransporter>()

    /** Adds a cart; only before the run. */
    fun cart(
        name: String,
        placement: TransporterPlacement,
        trips: List<String> = emptyList(),
        start: Double = 0.0,
        velocity: RVariableIfc = ConstantRV(10.0)
    ): GuidedTransporter {
        val t = GuidedTransporter(system, placement, velocity, name = name)
        carts.add(t)
        plans.add(Plan(placement, start, trips))
        return t
    }

    val actions = mutableListOf<Pair<Double, () -> Unit>>()
    val log = mutableListOf<String>()
    val outcomes = mutableMapOf<String, MutableList<Boolean>>()
    val drivers = mutableMapOf<String, Driver>()
    val finishedAt = mutableMapOf<String, Double>()

    inner class Driver(val cart: GuidedTransporter, val plan: Plan) : Entity("${cart.name}Driver") {
        val p = process {
            if (plan.start > 0.0) delay(plan.start)
            for (place in plan.trips) {
                val arrived = driveTo(cart, network.requireLocation(place))
                outcomes.getOrPut(cart.name) { mutableListOf() }.add(arrived)
                log.add("${cart.name} driver woke at ${"%.3f".format(time)} arrived=$arrived")
            }
            finishedAt[cart.name] = time
        }
    }

    override fun initialize() {
        carts.forEachIndexed { i, c ->
            val d = Driver(c, plans[i])
            drivers[c.name] = d
            activate(d.p)
        }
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
        fun run(length: Double = 200.0, configure: (GuidedHookShop) -> Unit): GuidedHookShop {
            val model = Model("GuidedHooks", autoCSVReports = false)
            val shop = GuidedHookShop(model)
            configure(shop)
            model.numberOfReplications = 1
            model.lengthOfReplication = length
            model.simulate()
            return shop
        }
    }
}

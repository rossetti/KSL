/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2024  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.examples.general.animationbundle

import ksl.examples.general.agent.WarehouseAGVExample
import ksl.simulation.Model

/**
 * Example 6 — autonomous AGVs in a warehouse, and the richest agent model here. Four AGVs travel a 30×30
 * grid around rack obstacles, bidding for pallet tasks (Contract-Net) and going away to recharge.
 *
 * What it shows that no other example does:
 *
 *  - **What each AGV is *doing*, not just where it is.** Every AGV cycles Idle → Bidding → Working →
 *    Charging, emitted as `AgentStateEntered`/`AgentStateExited`, and the layout maps those states to
 *    colours — the agent counterpart of a resource's busy/idle colouring. Watching four of them negotiate,
 *    fetch and peel off to charge is the model.
 *  - **Agents that coordinate.** The bidding is between agents, so the interesting behaviour is in how the
 *    four divide work rather than in any one of them.
 *  - **Only agents with a position are drawn.** The AGV bodies appear; the controller, the dispatcher and
 *    the task generator have no place in the warehouse and correctly do not. An agent shows up exactly when
 *    it is placed in a projection.
 *
 * Motion is cell-centred via `travelThrough`, so bodies travel between cell centres rather than hopping
 * corner to corner, and the racks come from the model's own `GridGraph` rather than being redrawn by hand.
 */
object Example06WarehouseAGV {

    fun buildModel(): Model {
        val m = Model("WarehouseAGVModel")
        val sys = WarehouseAGVExample(m, "warehouse")
        // Enable per-state TWResponses (TimeInIdle/Bidding/Working/Charging) for each AGV.
        for (agv in sys.agvs) agv.collectPerformance()
        m.numberOfReplications = 1
        m.lengthOfReplication = 300.0
        return m
    }

}

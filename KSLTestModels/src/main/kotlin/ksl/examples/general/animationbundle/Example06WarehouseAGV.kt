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
 * Example 6 — autonomous AGVs in a warehouse. Four AGVs travel a 30×30 grid with rack obstacles,
 * bidding on pallet tasks (Contract-Net) and recharging at stations. The richest agent demo, chosen
 * to surface:
 *  - **Statechart states unrendered (the big agent gap):** each AGV cycles Idle → Bidding →
 *    Working → Charging (emitted as `AgentStateEntered/Exited`), but the renderer can only draw a
 *    single color — you cannot see what an AGV is *doing*. This is the agent analog of resource
 *    busy/idle coloring.
 *  - **Continuous, cell-centered motion works well:** AGV bodies travel via `travelThrough` to cell
 *    centers, so they render cleanly (unlike grid hops at cell corners).
 *  - **Brain/body split:** the AGV bodies have positions and render; the controller/dispatcher/
 *    task-generator agents have no position and do not appear — which is correct, but means an
 *    agent's presence in the animation depends on whether it is ever placed in a projection.
 *  - **Obstacle authoring friction:** racks and chargers are hand-authored to match the model's
 *    `GridGraph` (no geometry import).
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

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

import ksl.examples.general.agent.BuildingEvacuationExample
import ksl.simulation.Model

/**
 * Example 4 — grid evacuation. Pedestrians on a 15×15 grid descend a distance field to one of two
 * exits (top-left, bottom-right) and **leave the building**. Chosen to surface the **agent-removal**
 * gap: the model calls `pedestrians.remove(...)` on evacuation, but there is no `AgentRemoved`
 * event, so the renderer has no way to know an agent left — evacuated pedestrians **ghost forever**
 * at the exit cells. The walls are the model's own `GridGraph` obstacles, which a layout draws from the
 * model's inventory.
 */
object Example04BuildingEvacuation {

    fun buildModel(): Model {
        val m = Model("BuildingEvacuationModel")
        BuildingEvacuationExample(m, "evacuation").apply { population = 40 }
        m.numberOfReplications = 1
        m.lengthOfReplication = 90.0
        return m
    }

}

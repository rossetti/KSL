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
 * Example 4 — grid evacuation. Pedestrians on a 15×15 grid descend a distance field to one of two exits
 * (top-left, bottom-right) and leave the building.
 *
 * The grid counterpart to [Example05PedestrianCrowd]: the same situation — a room emptying through exits —
 * with people stepping between cells under a distance field rather than moving continuously under social
 * forces. Watching the two together is the point of having both, because the difference between them is the
 * difference between the two spatial paradigms rather than between two models.
 *
 * Agents leave properly: `pedestrians.remove(...)` emits `AgentRemoved`, so an evacuated pedestrian stops
 * being drawn instead of ghosting at an exit cell. (This example was originally written to surface the
 * absence of that event.)
 *
 * The walls are the model's own: its `GridGraph` blocked cells are exported into the layout's space
 * geometry and drawn from there, so the picture cannot drift from what the model actually blocks.
 */
object Example04BuildingEvacuation {

    fun buildModel(): Model {
        val m = Model("BuildingEvacuationModel")
        BuildingEvacuationExample(m, "evacuation").apply { population = 40 }
        m.numberOfReplications = 1
        // The building is empty by t = 14, so a 90-unit replication spent most of the animation on an
        // evacuated building. Twenty leaves a short tail for the count to settle on.
        m.lengthOfReplication = 20.0
        return m
    }

}

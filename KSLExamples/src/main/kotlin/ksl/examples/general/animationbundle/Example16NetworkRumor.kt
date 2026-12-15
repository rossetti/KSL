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

import ksl.examples.general.agent.NetworkRumorExample
import ksl.simulation.Model

/**
 * Example 16 — rumor spread on a social network (G7). A `NetworkProjection` holds a `G(n, p)` friendship
 * graph; one seed agent starts informed and tells neighbors each step. The graph is non-spatial, so the
 * animation lays the people out on a **circle** (auto layout) and draws the friendship edges; each person
 * recolors from **uninformed** (blue) to **informed** (red) as the rumor reaches them.
 *
 * The network backdrop is derived from the trace (`NetworkDefined`), so a layout needs **no** space of its
 * own; authoring one would replace the derived network.
 */
object Example16NetworkRumor {

    private const val POPULATION = 30

    fun buildModel(): Model {
        val m = Model("NetworkRumorModel")
        NetworkRumorExample(m, "rumor").apply { population = POPULATION }
        m.numberOfReplications = 1
        m.lengthOfReplication = 120.0
        return m
    }

}

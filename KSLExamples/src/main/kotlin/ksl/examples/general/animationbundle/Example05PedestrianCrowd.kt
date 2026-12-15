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

import ksl.examples.general.agent.PedestrianCrowdExample
import ksl.simulation.Model

/**
 * Example 5 — continuous-space crowd. Pedestrians evacuate a 25×25 m room through a 3-cell doorway
 * in a wall (column 15), driven by Helbing social-force dynamics at `dt = 0.05`. Surfaces:
 *  - **Continuous motion** of agents (smooth, real-valued positions) — the continuous-space analog
 *    of Example 4's grid hops.
 *  - **Trace volume**: ~40 agents updating every 0.05 time units → tens of thousands of
 *    `AgentPositionChanged` events; a stress test for trace size and per-frame redraw.
 *  - **Removal gap again**: evacuated pedestrians `crowd.remove(...)` but ghost at the doorway.
 *  - **No heading**: dense flow at the doorway reads poorly as undifferentiated dots (no direction).
 */
object Example05PedestrianCrowd {

    fun buildModel(): Model {
        val m = Model("PedestrianCrowdModel")
        PedestrianCrowdExample(m, "crowd").apply { population = 40 }
        m.numberOfReplications = 1
                // The room is empty by t = 14.7 -- the last pedestrian is removed at the door -- so a 60-unit
        // replication spent three quarters of the animation on an empty room, and carried the trace size
        // to match. Twenty leaves a short tail for the counts to settle on.
        m.lengthOfReplication = 20.0
        return m
    }

}

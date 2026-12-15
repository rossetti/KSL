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

import ksl.examples.general.agent.DroneDeliveryExample
import ksl.simulation.Model

/**
 * Example 15 — 3D drone delivery, **flattened to 2D** (G8). Drones fly a 300×300×100 m airspace
 * (a `ContinuousVolume`), routing around no-fly zones via a `VoxelGraph`. The app is 2D, so the 3D
 * positions are projected onto the x–y plane (altitude/`z` is carried in the trace but ignored when
 * drawing). This exercises the G8 work: `ContinuousVolume` now emits `AgentPositionChanged` and a
 * flattened backdrop, so the model animates at all (previously it emitted nothing).
 *
 * The no-fly zones are 3D voxel obstacles in the `VoxelGraph`; they are flattened to a 2D footprint (a cell
 * is blocked if any layer there is blocked) and drawn via the grid-obstacle overlay — the voxel analog of
 * P5's grid-obstacle extraction. The demo shows the drones flying over the airspace, around the no-fly
 * footprints, with live delivery read-outs. The depot (where drones pick up) and the four delivery
 * (drop-off) points are marked, read from the model and projected to x–y. With the "Capture pulses"
 * overlay enabled (off by default), a transient ring flashes at a drop-off when a delivery completes there
 * (G-animated), so the otherwise-static markers come alive during Replay.
 */
object Example15DroneDelivery {

    fun buildModel(): Model {
        val m = Model("DroneDeliveryModel")
        DroneDeliveryExample(m, "drones")
        m.numberOfReplications = 1
        m.lengthOfReplication = 400.0
        return m
    }

}

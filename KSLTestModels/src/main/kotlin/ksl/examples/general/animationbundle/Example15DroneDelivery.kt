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
 * Example 15: 3D drone delivery. Drones fly a 300 by 300 by 100 m airspace (a `ContinuousVolume`), routing
 * around no-fly zones through a `VoxelGraph`. The trace carries the third dimension: each drone's height,
 * the airspace's height range, the no-fly zones as vertical runs of blocked voxels with their heights (and
 * their footprints, for a 2D player), the depot and drop-off points with their heights, and the height of
 * each delivery's marker pulse. A 2D player draws the x-y projection: drones over the airspace, around the
 * no-fly footprints, with live delivery read-outs and the depot and drop-off points marked. With the
 * "Capture pulses" overlay on (off by default), a ring flashes at a drop-off when a delivery completes there.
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

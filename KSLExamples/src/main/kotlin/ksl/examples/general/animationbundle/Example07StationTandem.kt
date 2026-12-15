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

import ksl.examples.general.models.station.StationNetworkTandemQueue
import ksl.simulation.Model

/**
 * Example 7 — station (flow-network) package. A two-station tandem queue built with `StationNetwork`.
 * Validates the station paradigm and surfaces its gaps. Element names are network-qualified
 * (network "TQ:Net"): stations `TQ:Net:Station1`, internal SResource `…:R`, queue `…:Q`.
 *
 * What renders: the static station markers, the per-station queues (dots), the SResource state
 * (box color), and the network response bars. What does **not**: the entities flowing **between**
 * stations — station entities are plain `QObject`s with no `EntityCreated`/type and the
 * `StationEntered/Exited` events aren't consumed by the renderer yet (see plan 8G). So this is a
 * structural/queue/resource animation, not entity flow.
 */
object Example07StationTandem {

    fun buildModel(): Model {
        val m = Model("StationTandemModel")
        StationNetworkTandemQueue(m, "TQ")
        m.numberOfReplications = 1
        m.lengthOfReplication = 300.0
        return m
    }

}

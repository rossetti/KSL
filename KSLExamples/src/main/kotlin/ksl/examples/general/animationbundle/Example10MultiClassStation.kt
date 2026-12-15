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

import ksl.examples.general.models.station.StationNetworkMultiClass
import ksl.simulation.Model

/**
 * Example 10 — multi-class station network (8G.1). Two customer classes (`TypeA`, `TypeB`) arrive
 * and share one server. Station entities are plain `QObject`s, but each carries a `qObjectType` and
 * the network resolves it to a class name, which `EnteredNetwork` now reports — so the renderer can
 * style the two classes differently (`TypeA` blue, `TypeB` orange) instead of with one generic
 * style. Demonstrates that station entities can be typed without touching `QObject` (Option A/3).
 */
object Example10MultiClassStation {

    fun buildModel(): Model {
        val m = Model("MultiClassStationModel")
        StationNetworkMultiClass(m, "MC")
        m.numberOfReplications = 1
        m.lengthOfReplication = 200.0
        return m
    }

}

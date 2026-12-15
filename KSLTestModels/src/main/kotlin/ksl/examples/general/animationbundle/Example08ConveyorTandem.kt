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

import ksl.examples.book.chapter8.TandemQueueWithConveyors
import ksl.simulation.Model

/**
 * Example 8 — conveyors. A tandem line where parts **ride a conveyor** between an entry, two work
 * stations, and an exit (segments Enter→Station1→Station2→Exit). Validates the conveyor paradigm.
 *
 * Conveyor parts ARE `ProcessModel.Entity`s, so they get `EntityCreated` (+type "Part") — better
 * than station QObjects. But the conveyor **rides do not render** today: `ConveyorRideStarted`
 * carries only `fromLocation`/`toLocation` **names** (no coordinates, no duration), there is no
 * conveyor layout element (belt geometry), and the renderer consumes no `Conveyor*` events (plan
 * 8G). So what renders here is the worker resources, their queues (waiting parts as dots), and the
 * WIP responses; the belt itself is drawn only as a static authored path.
 */
object Example08ConveyorTandem {

    fun buildModel(): Model {
        val m = Model("ConveyorTandemModel")
        TandemQueueWithConveyors(m, name = "ConveyorTQ")
        m.numberOfReplications = 1
        m.lengthOfReplication = 120.0
        return m
    }

}

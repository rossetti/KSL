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
 * stations, and an exit (segments Enter→Station1→Station2→Exit).
 *
 * The ride is what this one is for, and all of it renders:
 *
 *  - **The belt.** `ConveyorDefined` reports every anchor and the cell it sits at, so the belt is drawn as
 *    one square per cell running between the placed anchors, with travel arrows along it.
 *  - **The parts on it.** Each `ConveyorItemMoved` puts a part at its cell, so a part is watched moving
 *    along the belt rather than teleporting between stations, and the cells it occupies fill in behind it.
 *  - **Blockage.** A part that cannot get on because the entry is full draws at the entry with a red ring
 *    (`ConveyorEntryBlocked`), which is the thing an accumulating conveyor exists to demonstrate.
 *
 * A layout places the anchors; it may also supply a `ConveyorLayoutElement` to route the belt through
 * waypoints, which is what turns a loop conveyor into a loop rather than a line —
 * see the polished layout for [Example18ConveyorTestRepair].
 *
 * Conveyor parts ARE `ProcessModel.Entity`s, so they get `EntityCreated` (+type "Part") — better than
 * station QObjects.
 *
 * Note the trace size: a part moves one cell at a time, so a short run of a modest line produces tens of
 * thousands of `ConveyorItemMoved` events. This is the paradigm that writes the largest traces.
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

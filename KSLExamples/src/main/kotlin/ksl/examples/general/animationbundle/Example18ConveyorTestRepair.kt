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

import ksl.examples.book.chapter8.TestAndRepairShopWithConveyor
import ksl.simulation.Model

/**
 * Example 18 — the test-and-repair shop again, with the parts riding a **loop conveyor**.
 *
 * This is the same job shop as [Example13MovableResources] with its transport replaced: instead of workers
 * fetching parts, an accumulating loop belt runs Diagnostics → Test 1 → Test 2 → Repair → Test 3 and back
 * to Diagnostics, and a part rides it to whichever station its test plan calls for next. Seeing the two
 * side by side is the point — the same shop, two transport policies, two very different pictures.
 *
 * What a loop conveyor makes visible that a report does not:
 *
 *  - **A part can ride past the station it wants.** The belt only goes one way, so a plan that sends a part
 *    from Test 3 back to Test 1 means most of a lap. Its shipped layout draws the loop as a loop for exactly
 *    that reason: on a straight line the return leg is a lie.
 *  - **Accumulation.** The belt is accumulating, so a part blocked at a full entry stops while the belt
 *    keeps running beneath it, and parts bunch up behind it.
 *  - **Cells are a real resource.** A part occupies whole cells and a bigger test plan needs more of them,
 *    so the belt itself can be the constraint rather than the stations.
 *
 * Nothing here needs instrumenting: the conveyor reports its own definition and every ride.
 */
object Example18ConveyorTestRepair {

    fun buildModel(): Model {
        val m = Model("ConveyorTestRepairModel")
        TestAndRepairShopWithConveyor(m, name = "ConveyorTestRepair")
        m.numberOfReplications = 1
        // Matches Example13MovableResources, so the two transport policies can be watched over the same
        // stretch of shop time and compared.
        m.lengthOfReplication = 480.0
        return m
    }

}

/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2026  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.modeling.spatial

import ksl.modeling.entity.ResourceCIfc
import ksl.modeling.variable.RandomVariableCIfc
import ksl.modeling.variable.ResponseCIfc
import ksl.modeling.variable.TWResponseCIfc

/**
 *  What can be read of a movable resource pool without changing it: its members, counts, statistics, velocity and
 *  the initial values of its rules. A located depot exposes its pool through this, so that the pool is used only
 *  through the depot.
 */
interface MovableResourcePoolCIfc {
    /** The name of the pool. */
    val name: String

    /** The members now. */
    val resources: List<ResourceCIfc>

    /** The members now, by name. */
    val resourcesByName: Map<String, MovableResource>

    /** The members' busy units over time. */
    val numBusyUnits: TWResponseCIfc

    /** The members' active units over time. */
    val numActiveUnits: TWResponseCIfc

    /** The time-averaged busy units over the time-averaged active units, for each replication. */
    val fractionBusyUnits: ResponseCIfc

    /** The pool's velocity, which its members draw from. */
    val velocityRV: RandomVariableCIfc

    /** The selection rule each replication starts with. */
    val initialDefaultMovableResourceSelectionRule: MovableResourceSelectionRuleIfc

    /** The allocation rule each replication starts with. */
    val initialDefaultMovableResourceAllocationRule: MovableResourceAllocationRuleIfc
}

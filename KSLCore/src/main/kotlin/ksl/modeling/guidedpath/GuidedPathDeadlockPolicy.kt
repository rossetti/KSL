/*
 *     The KSL provides a discrete-event simulation library for the Kotlin programming language.
 *     Copyright (C) 2023  Manuel D. Rossetti, rossetti@uark.edu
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

package ksl.modeling.guidedpath

/**
 * What a guide path does when it finds a circular wait among its transporters.
 */
enum class GuidedPathDeadlockPolicy {

    /** Raises a `GuidedPathDeadlockException`, ending the run. The default. */
    THROW,

    /**
     * Ends the replication in which the deadlock formed, and goes on to the next. The deadlock is
     * counted in `NumDeadlocksDetected` and its time observed in `TimeToDeadlock`, so how often a
     * layout deadlocks, and how soon, can be estimated across replications.
     */
    END_REPLICATION
}

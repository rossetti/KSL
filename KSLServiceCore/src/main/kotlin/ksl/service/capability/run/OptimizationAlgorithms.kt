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


package ksl.service.capability.run

import ksl.app.config.optimization.SolverRegistry
import ksl.simopt.solvers.SolverAlgorithm

/**
 * The optimization algorithms the servers offer, named by the labels a document's solver `type` uses.
 */
object OptimizationAlgorithms {

    /** The label of the algorithm a request runs when it names none. */
    const val DEFAULT_LABEL = "stochasticHillClimbing"

    /** Every label, in the order the algorithms are listed. */
    val labels: List<String> = SolverRegistry.entries.map { it.label }

    /** The algorithm [label] names, or null when no algorithm has it. */
    fun forLabel(label: String): SolverAlgorithm? = SolverRegistry.entryForLabel(label)?.algorithm

    /** The message for a request naming [label], which no algorithm has. */
    fun unknown(label: String): String = "unknown algorithm '$label'; use one of ${labels.joinToString(", ")}"
}

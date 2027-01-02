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


package ksl.app.swing.simopt.algorithm

import kotlinx.coroutines.CoroutineScope
import ksl.app.validation.ValidationFeedbackBus
import ksl.simopt.solvers.SolverAlgorithm

/** Makes the card of each algorithm the app offers. */
object AlgorithmCards {

    private val factories: Map<SolverAlgorithm, (ValidationFeedbackBus, CoroutineScope) -> SolverSpecEditor<*>> =
        mapOf(
            SolverAlgorithm.STOCHASTIC_HILL_CLIMBING to ::HillClimbingEditor,
            SolverAlgorithm.SIMULATED_ANNEALING to ::AnnealingEditor,
            SolverAlgorithm.CROSS_ENTROPY to ::CrossEntropyEditor,
            SolverAlgorithm.R_SPLINE to ::RSplineEditor,
            SolverAlgorithm.GENETIC_ALGORITHM to ::GeneticAlgorithmEditor,
            SolverAlgorithm.PARTICLE_SWARM to ::ParticleSwarmEditor,
            SolverAlgorithm.BAYESIAN_OPTIMIZATION to ::BayesianOptimizationEditor,
            SolverAlgorithm.ISC to ::IscEditor
        )

    /** The algorithms that have a card. */
    val algorithms: Set<SolverAlgorithm> get() = factories.keys

    /** True when [algorithm] has a card. */
    fun hasCard(algorithm: SolverAlgorithm): Boolean = algorithm in factories

    /**
     * Makes [algorithm]'s card ([hasCard] says whether it has one).
     *
     * @param algorithm the algorithm
     * @param errors where the document's validation result is published
     * @param scope the scope that keeps the card's field markers listening
     */
    fun make(algorithm: SolverAlgorithm, errors: ValidationFeedbackBus, scope: CoroutineScope): SolverSpecEditor<*> {
        val factory = requireNotNull(factories[algorithm]) { "${algorithm.displayName} has no card." }
        return factory(errors, scope)
    }
}

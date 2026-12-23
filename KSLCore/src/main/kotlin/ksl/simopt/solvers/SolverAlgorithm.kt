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

package ksl.simopt.solvers

import ksl.simopt.problem.ProblemDefinition

/**
 *  The optimization algorithms KSLCore provides, each with what it requires of a problem and
 *  whether its random restart factory can run restarts concurrently.
 *
 *  An application lists the algorithms from this enum and checks a problem against one with
 *  [canSolve] before it builds a solver; the solvers' constructors apply the same rule, so the
 *  check predicts their refusal exactly.
 *
 *  @param displayName the name used in messages and in an application's list of algorithms
 */
enum class SolverAlgorithm(val displayName: String) {
    /** `ksl.simopt.solvers.algorithms.StochasticHillClimber` */
    STOCHASTIC_HILL_CLIMBING("Stochastic Hill Climbing"),

    /** `ksl.simopt.solvers.algorithms.SimulatedAnnealing` */
    SIMULATED_ANNEALING("Simulated Annealing"),

    /** `ksl.simopt.solvers.algorithms.CrossEntropySolver` */
    CROSS_ENTROPY("Cross-Entropy"),

    /** `ksl.simopt.solvers.algorithms.RSplineSolver`; requires integer-ordered inputs. */
    R_SPLINE("R-SPLINE"),

    /** `ksl.simopt.solvers.algorithms.genetic.GeneticAlgorithmSolver` */
    GENETIC_ALGORITHM("Genetic Algorithm"),

    /** `ksl.simopt.solvers.algorithms.pso.ParticleSwarmSolver` */
    PARTICLE_SWARM("Particle Swarm"),

    /** `ksl.simopt.solvers.algorithms.bo.BayesianOptimizationSolver` */
    BAYESIAN_OPTIMIZATION("Bayesian Optimization"),

    /** `ksl.simopt.solvers.algorithms.isc.ISCSolver`; requires integer-ordered inputs. */
    ISC("ISC"),

    /** `ksl.simopt.solvers.algorithms.isc.CompassSolver`; requires integer-ordered inputs and has no factory. */
    COMPASS("COMPASS"),

    /** `ksl.simopt.solvers.algorithms.isc.NichingGeneticAlgorithmSolver`; has no factory. */
    NICHING_GENETIC_ALGORITHM("Niching Genetic Algorithm");

    /**
     *  True when every input of a problem must be integer-ordered (unit-spaced), as R-SPLINE,
     *  ISC and COMPASS require, because they move one unit along a coordinate at a time.
     */
    val requiresIntegerOrderedInputs: Boolean
        get() = this == R_SPLINE || this == ISC || this == COMPASS

    /**
     *  True when the algorithm's random restart factory in the `Solver` companion accepts
     *  `concurrentRestarts` greater than 1. False for COMPASS and the niching genetic algorithm,
     *  which have no factories.
     */
    val supportsConcurrentRestarts: Boolean
        get() = this != COMPASS && this != NICHING_GENETIC_ALGORITHM

    /**
     *  The name the algorithm's constructor gives in its refusal of a problem. ISC names its
     *  COMPASS local phase, the part that needs unit steps.
     */
    private val requirementName: String
        get() = if (this == ISC) "ISC (its COMPASS local phase)" else displayName

    /**
     *  Says why this algorithm cannot solve a problem.
     *
     *  @param problem the problem to check
     *  @return null when the algorithm can solve the problem; otherwise the message its
     *  constructor would refuse it with, naming the inputs at fault
     */
    fun problemRequirementMessage(problem: ProblemDefinition): String? {
        if (requiresIntegerOrderedInputs && !problem.isIntegerOrdered) {
            return problem.integerOrderedRequirementMessage(requirementName)
        }
        return null
    }

    /**
     *  True when this algorithm can solve the problem, that is, when [problemRequirementMessage]
     *  returns null.
     *
     *  @param problem the problem to check
     */
    fun canSolve(problem: ProblemDefinition): Boolean = problemRequirementMessage(problem) == null
}

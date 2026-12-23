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

import ksl.simopt.evaluator.ParallelEvaluationOptions
import ksl.simopt.solvers.algorithms.CrossEntropySolver
import ksl.simopt.solvers.algorithms.RSplineSolver
import ksl.simopt.solvers.algorithms.SimulatedAnnealing
import ksl.simopt.solvers.algorithms.bo.BayesianOptimizationSolver
import ksl.simopt.solvers.algorithms.genetic.GeneticAlgorithmSolver
import ksl.simopt.solvers.algorithms.isc.NichingGeneticAlgorithmSolver
import ksl.simopt.solvers.algorithms.pso.ParticleSwarmSolver
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.simopt.solvers.algorithms.isc.CompassSolver
import ksl.simopt.solvers.algorithms.isc.ISCSolver
import ksl.simopt.solvers.algorithms.isc.IscTestSupport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 *  What each algorithm requires of a problem, stated once in [SolverAlgorithm] and applied by the
 *  constructors, and the check that predicts the concurrent-restart refusal.
 */
class SolverAlgorithmTest {

    private val integerProblem = IscTestSupport.boxProblem(dim = 2, granularity = 1.0)
    private val continuousProblem = IscTestSupport.boxProblem(dim = 2, granularity = 0.0)

    @Test
    @DisplayName("R-SPLINE, ISC and COMPASS require integer-ordered inputs; COMPASS and the niching GA have no restarts")
    fun flags() {
        val integerOnly = SolverAlgorithm.entries.filter { it.requiresIntegerOrderedInputs }.toSet()
        assertEquals(setOf(SolverAlgorithm.R_SPLINE, SolverAlgorithm.ISC, SolverAlgorithm.COMPASS), integerOnly)
        val noRestarts = SolverAlgorithm.entries.filter { !it.supportsConcurrentRestarts }.toSet()
        assertEquals(setOf(SolverAlgorithm.COMPASS, SolverAlgorithm.NICHING_GENETIC_ALGORITHM), noRestarts)
    }

    @Test
    @DisplayName("Every algorithm can solve an integer-ordered problem")
    fun everyAlgorithmSolvesAnIntegerProblem() {
        for (algorithm in SolverAlgorithm.entries) {
            assertNull(algorithm.problemRequirementMessage(integerProblem), algorithm.name)
            assertTrue(algorithm.canSolve(integerProblem), algorithm.name)
        }
    }

    @Test
    @DisplayName("The message for a continuous problem names the inputs at fault")
    fun messageNamesTheInputs() {
        for (algorithm in listOf(SolverAlgorithm.R_SPLINE, SolverAlgorithm.ISC, SolverAlgorithm.COMPASS)) {
            assertFalse(algorithm.canSolve(continuousProblem), algorithm.name)
            val message = algorithm.problemRequirementMessage(continuousProblem)!!
            assertTrue(message.contains("'x1'") && message.contains("'x2'"), message)
        }
        assertTrue(SolverAlgorithm.GENETIC_ALGORITHM.canSolve(continuousProblem))
    }

    @Test
    @DisplayName("Each constructor refuses with the enum's message")
    fun constructorsRefuseWithTheEnumsMessage() {
        val evaluator = IscTestSupport.FunctionEvaluator(continuousProblem, { 0.0 })
        val rspline = assertThrows<IllegalArgumentException> {
            RSplineSolver(continuousProblem, evaluator)
        }
        assertEquals(SolverAlgorithm.R_SPLINE.problemRequirementMessage(continuousProblem), rspline.message)
        val isc = assertThrows<IllegalArgumentException> {
            ISCSolver(continuousProblem, evaluator, replicationsPerEvaluation = 3)
        }
        assertEquals(SolverAlgorithm.ISC.problemRequirementMessage(continuousProblem), isc.message)
        val compass = assertThrows<IllegalArgumentException> {
            CompassSolver(continuousProblem, evaluator, replicationsPerEvaluation = 3)
        }
        assertEquals(SolverAlgorithm.COMPASS.problemRequirementMessage(continuousProblem), compass.message)
    }

    @Test
    @DisplayName("Each solver names its algorithm; a random restart names its inner solver's")
    fun solversNameTheirAlgorithm() {
        val evaluator = IscTestSupport.FunctionEvaluator(integerProblem, { 0.0 })
        val shc = StochasticHillClimber(integerProblem, evaluator, replicationsPerEvaluation = 3)
        assertEquals(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING, shc.algorithm)
        assertEquals(SolverAlgorithm.ISC, ISCSolver(integerProblem, evaluator, replicationsPerEvaluation = 3).algorithm)
        assertEquals(SolverAlgorithm.R_SPLINE, RSplineSolver(integerProblem, evaluator).algorithm)
        val n = 3
        val expected = mapOf(
            SolverAlgorithm.SIMULATED_ANNEALING to SimulatedAnnealing(integerProblem, evaluator, replicationsPerEvaluation = n),
            SolverAlgorithm.CROSS_ENTROPY to CrossEntropySolver(integerProblem, evaluator, replicationsPerEvaluation = n),
            SolverAlgorithm.GENETIC_ALGORITHM to GeneticAlgorithmSolver(integerProblem, evaluator, replicationsPerEvaluation = n),
            SolverAlgorithm.PARTICLE_SWARM to ParticleSwarmSolver(integerProblem, evaluator, replicationsPerEvaluation = n),
            SolverAlgorithm.BAYESIAN_OPTIMIZATION to BayesianOptimizationSolver(integerProblem, evaluator, replicationsPerEvaluation = n),
            SolverAlgorithm.COMPASS to CompassSolver(integerProblem, evaluator, replicationsPerEvaluation = n),
            SolverAlgorithm.NICHING_GENETIC_ALGORITHM to NichingGeneticAlgorithmSolver(integerProblem, evaluator, replicationsPerEvaluation = n)
        )
        for ((algorithm, solver) in expected) assertEquals(algorithm, solver.algorithm, solver::class.simpleName)
        val restart = RandomRestartSolver(restartingSolver = shc)
        assertNull(restart.algorithm)
        assertEquals(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING, restart.innerAlgorithm)
    }

    @Test
    @DisplayName("Parallel evaluation combines with one restart at a time only")
    fun parallelEvaluationAndConcurrentRestarts() {
        assertTrue(ParallelEvaluationOptions(enabled = true).canCombineWithConcurrentRestarts(1))
        assertFalse(ParallelEvaluationOptions(enabled = true).canCombineWithConcurrentRestarts(2))
        assertTrue(ParallelEvaluationOptions().canCombineWithConcurrentRestarts(4))
    }
}

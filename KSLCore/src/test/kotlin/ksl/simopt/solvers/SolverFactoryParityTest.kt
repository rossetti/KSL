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

import ksl.examples.general.simopt.BuildLKModel
import ksl.examples.general.simopt.makeLKInventoryModelProblemDefinition
import ksl.simopt.evaluator.Evaluator
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.ParallelEvaluationOptions
import ksl.simopt.evaluator.SolutionEqualityIfc
import ksl.simopt.solvers.algorithms.CrossEntropySolver
import ksl.simopt.solvers.algorithms.RSplineSolver
import ksl.simopt.solvers.algorithms.bo.BestObservedIncumbent
import ksl.simopt.solvers.algorithms.bo.RandomFeasibleDesign
import ksl.simopt.solvers.algorithms.genetic.GeneticAlgorithmSolver
import ksl.simopt.solvers.algorithms.pso.ParticleSwarmSolver
import ksl.simopt.solvers.algorithms.pso.UniformRandomVelocity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  The model-builder factory and the evaluator factory of each algorithm put a solver together in
 *  one place, so the same settings give the same solver from either, and every constructor setting
 *  can be reached from both.
 */
class SolverFactoryParityTest {

    private val pd = makeLKInventoryModelProblemDefinition()

    private fun evaluator(): EvaluatorIfc = Evaluator.createProblemEvaluator(problemDefinition = pd, modelBuilder = BuildLKModel)

    /** The configuration of two solvers, less the stream provider instance each was given. */
    private fun assertSameConfiguration(a: Solver, b: Solver) {
        assertEquals(a::class, b::class)
        assertEquals(a.configurationProperties, b.configurationProperties)
    }

    private val sameInputs = SolutionEqualityIfc { first, second -> first.inputMap == second.inputMap }

    @Test
    @DisplayName("Each algorithm's two factory forms give the same solver for the same settings")
    fun bothFormsGiveTheSameSolver() {
        val m = BuildLKModel
        val pairs: List<Pair<Solver, Solver>> = listOf(
            Solver.createStochasticHillClimberSolver(pd, m, maxIterations = 7, name = "s") to
                Solver.createStochasticHillClimberSolver(pd, evaluator(), maxIterations = 7, name = "s"),
            Solver.createSimulatedAnnealingSolver(pd, m, maxIterations = 7, name = "s") to
                Solver.createSimulatedAnnealingSolver(pd, evaluator(), maxIterations = 7, name = "s"),
            Solver.createCrossEntropySolver(pd, m, maxIterations = 7, name = "s") to
                Solver.createCrossEntropySolver(pd, evaluator(), maxIterations = 7, name = "s"),
            Solver.createRSplineSolver(pd, m, maxIterations = 7, name = "s") to
                Solver.createRSplineSolver(pd, evaluator(), maxIterations = 7, name = "s"),
            Solver.createGeneticAlgorithmSolver(pd, m, populationSize = 12, name = "s") to
                Solver.createGeneticAlgorithmSolver(pd, evaluator(), populationSize = 12, name = "s"),
            Solver.createParticleSwarmSolver(pd, m, swarmSize = 9, name = "s", parallelOptions = ParallelEvaluationOptions()) to
                Solver.createParticleSwarmSolver(pd, evaluator(), swarmSize = 9, name = "s"),
            Solver.createBayesianOptimizationSolver(pd, m, initialDesignSize = 4, name = "s") to
                Solver.createBayesianOptimizationSolver(pd, evaluator(), initialDesignSize = 4, name = "s"),
            Solver.createISCSolver(pd, m, skipGlobalPhase = true, name = "s") to
                Solver.createISCSolver(pd, evaluator(), skipGlobalPhase = true, name = "s")
        )
        for ((fromBuilder, fromEvaluator) in pairs) {
            assertSameConfiguration(fromBuilder, fromEvaluator)
        }
    }

    @Test
    @DisplayName("Settings the factories lacked reach the solver from both forms")
    fun newSettingsReachTheSolver() {
        val m = BuildLKModel
        for (ce in listOf(
            Solver.createCrossEntropySolver(pd, m, solutionEqualityChecker = sameInputs),
            Solver.createCrossEntropySolver(pd, evaluator(), solutionEqualityChecker = sameInputs)
        )) assertSame(sameInputs, (ce as CrossEntropySolver).solutionChecker.equalityChecker)
        for (ga in listOf(
            Solver.createGeneticAlgorithmSolver(pd, m, solutionEqualityChecker = sameInputs),
            Solver.createGeneticAlgorithmSolver(pd, evaluator(), solutionEqualityChecker = sameInputs)
        )) assertSame(sameInputs, (ga as GeneticAlgorithmSolver).solutionChecker.equalityChecker)
        for (rs in listOf(
            Solver.createRSplineSolver(pd, m, solutionEqualityChecker = sameInputs),
            Solver.createRSplineSolver(pd, evaluator(), solutionEqualityChecker = sameInputs)
        )) assertSame(sameInputs, (rs as RSplineSolver).solutionChecker.equalityChecker)
        for (pso in listOf(
            Solver.createParticleSwarmSolver(pd, m, velocityInitializer = UniformRandomVelocity(), solutionEqualityChecker = sameInputs),
            Solver.createParticleSwarmSolver(pd, evaluator(), velocityInitializer = UniformRandomVelocity(), solutionEqualityChecker = sameInputs)
        )) {
            assertEquals("UniformRandomVelocity", pso.configurationProperties["velocityInitializer"])
            assertSame(sameInputs, (pso as ParticleSwarmSolver).solutionChecker.equalityChecker)
        }
        for (bo in listOf(
            Solver.createBayesianOptimizationSolver(pd, m, initialDesign = RandomFeasibleDesign(), incumbentRule = BestObservedIncumbent()),
            Solver.createBayesianOptimizationSolver(pd, evaluator(), initialDesign = RandomFeasibleDesign(), incumbentRule = BestObservedIncumbent())
        )) {
            assertEquals("RandomFeasibleDesign", bo.configurationProperties["initialDesign"])
            assertEquals("BestObservedIncumbent", bo.configurationProperties["incumbentRule"])
        }
        for (isc in listOf(
            Solver.createISCSolver(pd, m, maxLocalPhaseReplications = 1234, maxCleanUpReplicationsPerSystem = 777),
            Solver.createISCSolver(pd, evaluator(), maxLocalPhaseReplications = 1234, maxCleanUpReplicationsPerSystem = 777),
        )) {
            assertEquals("1234", isc.configurationProperties["maxLocalPhaseReplications"])
            assertEquals("777", isc.configurationProperties["maxCleanUpReplicationsPerSystem"])
        }
        val restart = Solver.createRandomRestartISCSolver(pd, m, maxLocalPhaseReplications = 1234, maxCleanUpReplicationsPerSystem = 777)
        assertEquals("1234", restart.restartingSolver.configurationProperties["maxLocalPhaseReplications"])
        assertEquals("777", restart.restartingSolver.configurationProperties["maxCleanUpReplicationsPerSystem"])
    }
}

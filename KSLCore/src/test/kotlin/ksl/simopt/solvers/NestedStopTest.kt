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
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.simopt.solvers.algorithms.isc.CompassSolver
import ksl.simopt.solvers.algorithms.isc.ISCSolver
import ksl.simopt.solvers.algorithms.isc.IscTestSupport
import ksl.simopt.solvers.algorithms.isc.NichingGeneticAlgorithmSolver
import ksl.utilities.random.rng.RNStreamProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  A stop sent to a solver that runs another solver inside one of its iterations reaches the inner
 *  solver: ISC's niching genetic algorithm and COMPASS phases, and a sequential random restart's
 *  inner solver. Without that, the stop waits for the inner solver to finish on its own.
 */
class NestedStopTest {

    private fun problem(): ProblemDefinition =
        IscTestSupport.boxProblem(dim = 1, lb = 0.0, ub = 30.0, granularity = 1.0)

    private fun bimodal(x: DoubleArray): Double =
        minOf((x[0] - 8.0) * (x[0] - 8.0), (x[0] - 22.0) * (x[0] - 22.0))

    private fun unimodal(x: DoubleArray): Double = (x[0] - 15.0) * (x[0] - 15.0)

    @Test
    @DisplayName("A stop during ISC's global phase ends it after the niching GA's current iteration, with no clean-up")
    fun stopInTheGlobalPhase() {
        val pd = problem()
        val evaluator = IscTestSupport.FunctionEvaluator(pd, ::bimodal)
        val sp = RNStreamProvider()
        val nga = NichingGeneticAlgorithmSolver(
            problemDefinition = pd, evaluator = evaluator, streamNum = 3, streamProvider = sp,
            populationSize = 12, maxIterations = 15, replicationsPerEvaluation = 3
        )
        val isc = ISCSolver(
            problemDefinition = pd, evaluator = evaluator, streamNum = 1, streamProvider = sp,
            replicationsPerEvaluation = 3, deltaC = 1.0, globalPhase = nga
        )
        nga.iterationEmitter.attach { if (it.iterationNumber == 2) isc.stopIterations("stop in the global phase") }
        isc.runAllIterations()
        assertEquals(2, nga.iterationCounter, "the niching GA stops after the iteration in which the stop arrived")
        assertEquals(0, isc.localOptima.size, "no local search runs after the stop")
        assertEquals(isc.bestSolution, isc.recommendedSolution)
        assertNull(isc.recommendedSolutionInterval, "no clean-up ran")
    }

    @Test
    @DisplayName("A stop during ISC's local phase ends that search after COMPASS's current iteration, then cleans up")
    fun stopInTheLocalPhase() {
        val pd = problem()
        val evaluator = IscTestSupport.FunctionEvaluator(pd, ::unimodal)
        val sp = RNStreamProvider()
        val searches = mutableListOf<CompassSolver>()
        lateinit var isc: ISCSolver
        isc = ISCSolver(
            problemDefinition = pd, evaluator = evaluator, streamNum = 1, streamProvider = sp,
            replicationsPerEvaluation = 3, deltaC = 1.0, skipGlobalPhase = true,
            localPhaseFactory = { seed ->
                CompassSolver(
                    problemDefinition = pd, evaluator = evaluator, streamNum = 0, streamProvider = sp,
                    deltaL = 1.0, maxIterations = 25, replicationsPerEvaluation = 3
                ).also { compass ->
                    compass.seed = seed
                    compass.iterationEmitter.attach {
                        if (it.iterationNumber == 1) isc.stopIterations("stop in the local phase")
                    }
                    searches.add(compass)
                }
            }
        )
        isc.startingPoint = pd.toInputMap(mutableMapOf("x1" to 0.0))
        isc.runAllIterations()
        assertEquals(1, searches.size)
        assertEquals(1, searches[0].iterationCounter, "COMPASS stops after the iteration in which the stop arrived")
        assertEquals(1, isc.localOptima.size)
        assertNotNull(isc.recommendedSolutionInterval, "the optimum found so far is cleaned up")
        assertEquals(isc.currentSolution, isc.recommendedSolution)
    }

    @Test
    @DisplayName("A stop that arrives as ISC hands over to a local search, before that search starts, still applies")
    fun stopBeforeTheInnerSolverStarts() {
        val pd = problem()
        val evaluator = IscTestSupport.FunctionEvaluator(pd, ::unimodal)
        val sp = RNStreamProvider()
        val searches = mutableListOf<CompassSolver>()
        lateinit var isc: ISCSolver
        isc = ISCSolver(
            problemDefinition = pd, evaluator = evaluator, streamNum = 1, streamProvider = sp,
            replicationsPerEvaluation = 3, deltaC = 1.0, skipGlobalPhase = true,
            localPhaseFactory = { seed ->
                // the stop arrives while ISC is building the search it is about to run
                isc.stopIterations("stop during the hand-over")
                CompassSolver(
                    problemDefinition = pd, evaluator = evaluator, streamNum = 0, streamProvider = sp,
                    deltaL = 1.0, maxIterations = 25, replicationsPerEvaluation = 3
                ).also { it.seed = seed; searches.add(it) }
            }
        )
        isc.startingPoint = pd.toInputMap(mutableMapOf("x1" to 0.0))
        isc.runAllIterations()
        assertEquals(1, searches.size)
        // a solver checks for a stop after each iteration, so the stop ends the search after its first
        assertEquals(1, searches[0].iterationCounter, "the search stops after its first iteration")
    }

    @Test
    @DisplayName("A stop sent to a sequential random restart ends the running restart after its current iteration")
    fun stopASequentialRestart() {
        val pd = problem()
        val evaluator = IscTestSupport.FunctionEvaluator(pd, ::unimodal)
        val shc = StochasticHillClimber(pd, evaluator, maximumIterations = 50, replicationsPerEvaluation = 3, streamNum = 1)
        val restart = RandomRestartSolver(restartingSolver = shc, maxNumRestarts = 3, streamNum = 2)
        restart.startingPoint = pd.toInputMap(mutableMapOf("x1" to 0.0))
        shc.iterationEmitter.attach { if (it.iterationNumber == 2) restart.stopIterations("stop the restart") }
        restart.runAllIterations()
        assertEquals(2, shc.iterationCounter, "the running restart stops after the iteration in which the stop arrived")
        assertEquals(1, restart.iterationCounter, "no further restart begins")
    }
}

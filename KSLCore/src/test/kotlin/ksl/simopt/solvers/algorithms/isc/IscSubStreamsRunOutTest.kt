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

package ksl.simopt.solvers.algorithms.isc

import ksl.simopt.evaluator.Evaluator
import ksl.simopt.evaluator.ResponseFunctionIfc
import ksl.simopt.evaluator.ResponseFunctionOracle
import ksl.simopt.evaluator.StreamTapePolicy
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.SolverResult
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.utilities.random.rvariable.NormalRV
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  ISC, COMPASS and a random restart on a tape with too few sub-streams for the run: wherever the sub-streams run out (the global
 *  phase, a local search, a test of local optimality or the clean-up), the run ends for that reason with the best
 *  solution it found. The objective is noisy, with minima at x = 4 and x = 16.
 */
class IscSubStreamsRunOutTest {

    private val problem = ProblemDefinition(
        problemName = "TwoMinima", modelIdentifier = "TwoMinima", objFnResponseName = "y", inputNames = listOf("x")
    ).also { it.inputVariable("x", 0.0, 20.0, 1.0) }

    private fun evaluator(subStreams: Long): Evaluator {
        val oracle = ResponseFunctionOracle(
            modelIdentifier = "TwoMinima",
            responseNames = setOf("y"),
            responseFunctionBuilder = { streamProvider ->
                val noise = NormalRV(0.0, 25.0, 1, streamProvider)
                ResponseFunctionIfc { inputs ->
                    val x = inputs.getValue("x")
                    mapOf("y" to minOf((x - 4.0) * (x - 4.0), (x - 16.0) * (x - 16.0) + 0.5) / 4.0 + noise.value)
                }
            },
            streamTapePolicy = StreamTapePolicy(initialPosition = 0, blockSize = subStreams, blockLimit = 1)
        )
        return Evaluator(problem, oracle)
    }

    private fun isc(subStreams: Long) = ISCSolver(
        problem, evaluator(subStreams), deltaC = 1.0, replicationsPerEvaluation = 30, globalBudget = 1500
    )

    private fun assertRanOut(solver: Solver, subStreams: Long) {
        assertTrue(solver.ranOutOfSubStreams, "$subStreams sub-streams")
        assertEquals(SolverResult.NO_SUB_STREAMS_LEFT, (solver.solverResult as SolverResult.Completed).terminationReason)
        assertTrue(solver.recommendedSolution.isValid, "$subStreams sub-streams")
    }

    @Test
    @DisplayName("ISC ends its run when the sub-streams run out, whichever phase it is in")
    fun iscEndsInAnyPhase() {
        val phases = mutableSetOf<ISCSolver.Phase>()
        for (subStreams in listOf(200L, 2_000L, 3_000L, 4_000L, 6_000L)) {
            val solver = isc(subStreams)
            solver.runAllIterations()
            assertRanOut(solver, subStreams)
            assertTrue(solver.localOptima.all { it.isValid }, "$subStreams sub-streams")
            phases.add(solver.phase)
        }
        assertTrue(phases.containsAll(listOf(ISCSolver.Phase.GLOBAL, ISCSolver.Phase.LOCAL, ISCSolver.Phase.CLEANUP))) { "$phases" }
    }

    @Test
    @DisplayName("ISC whose global phase runs out searches no seed and reports no optimum")
    fun iscRunsOutInItsGlobalPhase() {
        val solver = isc(200)
        solver.runAllIterations()
        assertEquals(ISCSolver.Phase.GLOBAL, solver.phase)
        assertEquals(0, solver.localOptima.size)
        assertEquals(solver.bestSolution, solver.recommendedSolution)
        assertNull(solver.recommendedSolutionInterval)
    }

    @Test
    @DisplayName("COMPASS ends its run when the sub-streams run out in its test of local optimality")
    fun compassEndsInItsStoppingTest() {
        for (subStreams in listOf(300L, 600L)) {
            val solver = CompassSolver(problem, evaluator(subStreams), deltaL = 0.5, replicationsPerEvaluation = 30)
            solver.runAllIterations()
            assertRanOut(solver, subStreams)
        }
    }

    @Test
    @DisplayName("The result of a stepped COMPASS run that ran out is read without evaluating again")
    fun theResultOfASteppedRunIsReadable() {
        val solver = CompassSolver(problem, evaluator(300), deltaL = 0.5, replicationsPerEvaluation = 30)
        solver.initialize()
        while (solver.hasNextIteration()) solver.runNextIteration()
        val spent = solver.numReplicationsRequested
        val result = solver.solverResult as SolverResult.Completed
        assertEquals(false, result.isStoppingCriteriaMet)
        assertEquals(spent, solver.numReplicationsRequested)
        solver.endIterations()
        assertRanOut(solver, 300)
    }

    @Test
    @DisplayName("ISC goes on when an inner solver ran out on an evaluator of its own")
    fun anInnerSolversOwnEvaluatorDoesNotStopIsc() {
        val solver = ISCSolver(
            problem, evaluator(100_000), deltaC = 1.0, replicationsPerEvaluation = 30,
            globalPhase = NichingGeneticAlgorithmSolver(problem, evaluator(1_500), maxIterations = 20, replicationsPerEvaluation = 30)
        )
        solver.runAllIterations()
        assertEquals(ISCSolver.Phase.DONE, solver.phase)
        assertEquals(false, solver.ranOutOfSubStreams)
        assertTrue(solver.localOptima.isNotEmpty())
    }

    @Test
    @DisplayName("A random restart that runs out keeps a solution it evaluated as its current one")
    fun aRestartThatRunsOutKeepsAnEvaluatedSolution() {
        // a step of one evaluation, so that some runs end as a restart evaluates its starting point
        for (subStreams in 30L..600L step 30L) {
            val climber = StochasticHillClimber(
                problem, evaluator(subStreams), maximumIterations = 4, replicationsPerEvaluation = 30, streamNum = 1
            )
            val solver = RandomRestartSolver(climber, maxNumRestarts = 50, streamNum = 2)
            solver.runAllIterations()
            assertRanOut(solver, subStreams)
            assertTrue(solver.currentSolution.isValid, "$subStreams sub-streams")
        }
    }
}

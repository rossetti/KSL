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
import ksl.simopt.evaluator.ParallelEvaluationOptions
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.algorithms.CENormalSampler
import ksl.simopt.solvers.algorithms.CESampler
import ksl.simopt.solvers.algorithms.CoolingScheduleIfc
import ksl.simopt.solvers.algorithms.ExponentialCoolingSchedule
import ksl.simopt.solvers.algorithms.LinearCoolingSchedule
import ksl.simopt.solvers.algorithms.LogarithmicCoolingSchedule
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.algorithms.bo.GaussianProcessModel
import ksl.simopt.solvers.algorithms.bo.SurrogateModelIfc
import ksl.simopt.solvers.algorithms.canCopy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Collections
import java.util.IdentityHashMap

/**
 *  Every algorithm with a restart factory can run its restarts concurrently. A strategy object
 *  holding the state of one run (the cross-entropy sampler, the Bayesian surrogate) is built per
 *  restart from a supplier, never shared.
 */
class ConcurrentRestartFactoryTest {

    private val pd = makeLKInventoryModelProblemDefinition()
    private val start = mutableMapOf("Inventory.orderQuantity" to 20.0, "Inventory.reorderPoint" to 5.0)

    /** The six restart factories newly able to run concurrently, small enough to run quickly. */
    private fun factories(concurrentRestarts: Int): Map<String, () -> RandomRestartSolver> = mapOf(
        "cross-entropy" to {
            Solver.createRandomRestartCrossEntropySolver(
                pd, BuildLKModel, maxNumRestarts = 2, startingPoint = start, maxIterations = 2,
                replicationsPerEvaluation = 2, streamNum = 1, concurrentRestarts = concurrentRestarts
            )
        },
        "R-SPLINE" to {
            Solver.createRandomRestartRSplineSolver(
                pd, BuildLKModel, maxNumRestarts = 2, startingPoint = start, initialNumReps = 2, maxIterations = 2,
                streamNum = 1, concurrentRestarts = concurrentRestarts
            )
        },
        "genetic algorithm" to {
            Solver.createRandomRestartGeneticAlgorithmSolver(
                pd, BuildLKModel, maxNumRestarts = 2, startingPoint = start, populationSize = 6, maxIterations = 2,
                replicationsPerEvaluation = 2, streamNum = 1, concurrentRestarts = concurrentRestarts
            )
        },
        "particle swarm" to {
            Solver.createRandomRestartParticleSwarmSolver(
                pd, BuildLKModel, maxNumRestarts = 2, startingPoint = start, swarmSize = 5, maxIterations = 2,
                replicationsPerEvaluation = 2, streamNum = 1, parallelOptions = ParallelEvaluationOptions(),
                concurrentRestarts = concurrentRestarts
            )
        },
        "Bayesian optimization" to {
            Solver.createRandomRestartBayesianOptimizationSolver(
                pd, BuildLKModel, maxNumRestarts = 2, startingPoint = start, initialDesignSize = 3, maxIterations = 2,
                replicationsPerEvaluation = 2, streamNum = 1, concurrentRestarts = concurrentRestarts
            )
        },
        "ISC" to {
            Solver.createRandomRestartISCSolver(
                pd, BuildLKModel, maxNumRestarts = 2, skipGlobalPhase = true, startingPoint = start, maxIterations = 2,
                replicationsPerEvaluation = 2, streamNum = 1, concurrentRestarts = concurrentRestarts,
                maxLocalPhaseReplications = 40, maxCleanUpReplicationsPerSystem = 20
            )
        }
    )

    @Test
    @DisplayName("Each of the six restart factories runs two restarts concurrently, and reproduces itself")
    fun sixFactoriesRunConcurrently() {
        for ((algorithm, make) in factories(concurrentRestarts = 2)) {
            val first = make()
            assertTrue(first.isConcurrentMode, algorithm)
            first.runAllIterations()
            assertEquals(2, first.iterationCounter, "$algorithm: both restarts are reported")
            val second = make()
            second.runAllIterations()
            assertEquals(first.recommendedSolution.inputMap, second.recommendedSolution.inputMap, algorithm)
            assertEquals(first.recommendedSolution.estimatedObjFncValue, second.recommendedSolution.estimatedObjFncValue, algorithm)
        }
    }

    @Test
    @DisplayName("A supplier builds one sampler or surrogate for each restart")
    fun suppliersBuildOnePerRestart() {
        val samplers: MutableSet<CESampler> = Collections.newSetFromMap(IdentityHashMap())
        val ce = Solver.createRandomRestartCrossEntropySolver(
            pd, BuildLKModel, maxNumRestarts = 2, startingPoint = start, maxIterations = 2, replicationsPerEvaluation = 2,
            streamNum = 1, concurrentRestarts = 2,
            ceSamplerFactory = { p: ProblemDefinition -> synchronized(samplers) { CENormalSampler(p).also { samplers.add(it) } } }
        )
        ce.runAllIterations()
        // one for each restart, and one for the prototype the restart solver reports its configuration from
        assertEquals(3, samplers.size)
        val surrogates: MutableSet<SurrogateModelIfc> = Collections.newSetFromMap(IdentityHashMap())
        val bo = Solver.createRandomRestartBayesianOptimizationSolver(
            pd, BuildLKModel, maxNumRestarts = 2, startingPoint = start, initialDesignSize = 3, maxIterations = 2,
            replicationsPerEvaluation = 2, streamNum = 1, concurrentRestarts = 2,
            surrogateFactory = { p: ProblemDefinition -> synchronized(surrogates) { GaussianProcessModel(p).also { surrogates.add(it) } } }
        )
        bo.runAllIterations()
        assertEquals(3, surrogates.size)
    }

    @Test
    @DisplayName("Concurrent restarts draw different solver streams")
    fun concurrentRestartsDrawDifferentSolverStreams() {
        val samplers: MutableSet<CESampler> = Collections.newSetFromMap(IdentityHashMap())
        val ce = Solver.createRandomRestartCrossEntropySolver(
            pd, BuildLKModel, maxNumRestarts = 2, startingPoint = start, maxIterations = 2, replicationsPerEvaluation = 2,
            streamNum = 1, concurrentRestarts = 2,
            ceSamplerFactory = { p: ProblemDefinition -> synchronized(samplers) { CENormalSampler(p).also { samplers.add(it) } } }
        )
        ce.runAllIterations()
        // the first draw of each sampler's current sub-stream: restart 1's differs from restart 0's, and the
        // prototype, which never runs, draws as restart 0 does
        val firstDraws = samplers.map { it.rnStream.resetStartSubStream(); it.rnStream.randU01() }
        assertEquals(2, firstDraws.toSet().size) { "first draws of the restarts and the prototype: $firstDraws" }
    }

    @Test
    @DisplayName("An instance sampler or surrogate with concurrent restarts is refused, naming the supplier")
    fun sharedStatefulStrategiesAreRefused() {
        val ce = assertThrows<IllegalArgumentException> {
            Solver.createRandomRestartCrossEntropySolver(pd, BuildLKModel, ceSampler = CENormalSampler(pd), concurrentRestarts = 2)
        }
        assertTrue(ce.message!!.contains("ceSamplerFactory"), ce.message)
        val bo = assertThrows<IllegalArgumentException> {
            Solver.createRandomRestartBayesianOptimizationSolver(pd, BuildLKModel, surrogate = GaussianProcessModel(pd), concurrentRestarts = 2)
        }
        assertTrue(bo.message!!.contains("surrogateFactory"), bo.message)
        // sequentially, one instance serves the one inner solver, as before
        Solver.createRandomRestartCrossEntropySolver(pd, BuildLKModel, ceSampler = CENormalSampler(pd))
    }

    @Test
    @DisplayName("Every restart factory refuses parallel evaluation with concurrent restarts")
    fun parallelEvaluationIsRefusedByEveryFactory() {
        val on = ParallelEvaluationOptions(enabled = true)
        val calls: List<() -> Any> = listOf(
            { Solver.createRandomRestartStochasticHillClimberSolver(pd, BuildLKModel, parallelOptions = on, concurrentRestarts = 2) },
            { Solver.createRandomRestartSimulatedAnnealingSolver(pd, BuildLKModel, parallelOptions = on, concurrentRestarts = 2) },
            { Solver.createRandomRestartCrossEntropySolver(pd, BuildLKModel, parallelOptions = on, concurrentRestarts = 2) },
            { Solver.createRandomRestartRSplineSolver(pd, BuildLKModel, parallelOptions = on, concurrentRestarts = 2) },
            { Solver.createRandomRestartGeneticAlgorithmSolver(pd, BuildLKModel, parallelOptions = on, concurrentRestarts = 2) },
            { Solver.createRandomRestartParticleSwarmSolver(pd, BuildLKModel, concurrentRestarts = 2) },
            { Solver.createRandomRestartBayesianOptimizationSolver(pd, BuildLKModel, parallelOptions = on, concurrentRestarts = 2) },
            { Solver.createRandomRestartISCSolver(pd, BuildLKModel, parallelOptions = on, concurrentRestarts = 2) }
        )
        for (call in calls) {
            val e = assertThrows<IllegalArgumentException> { call() }
            assertTrue(e.message!!.contains("mutually exclusive"), e.message)
        }
    }

    @Test
    @DisplayName("The library's cooling schedules can be copied; a custom one cannot, and annealing refuses it concurrently")
    fun coolingSchedulesCanCopy() {
        assertTrue(ExponentialCoolingSchedule(100.0).canCopy())
        assertTrue(LinearCoolingSchedule(100.0, 1.0, 50).canCopy())
        assertTrue(LogarithmicCoolingSchedule(100.0).canCopy())
        val custom = object : CoolingScheduleIfc by ExponentialCoolingSchedule(100.0) {}
        assertFalse(custom.canCopy())
        val e = assertThrows<IllegalArgumentException> {
            Solver.createRandomRestartSimulatedAnnealingSolver(pd, BuildLKModel, coolingSchedule = custom, concurrentRestarts = 2)
        }
        assertTrue(e.message!!.contains("canCopy"), e.message)
    }

    @Test
    @DisplayName("R-SPLINE's restart factory refuses a replication count, which its growth schedule sets")
    fun rSplineRefusesAReplicationCount() {
        val e = assertThrows<IllegalArgumentException> {
            Solver.createRandomRestartRSplineSolver(pd, BuildLKModel, replicationsPerEvaluation = Solver.defaultReplicationsPerEvaluation + 1)
        }
        assertTrue(e.message!!.contains("growth schedule"), e.message)
        Solver.createRandomRestartRSplineSolver(pd, BuildLKModel)
    }
}

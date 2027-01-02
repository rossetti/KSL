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


package ksl.app.validation

import ksl.app.config.ModelReference
import ksl.app.config.ModelRunTemplate
import ksl.app.config.optimization.CESamplerSpec
import ksl.app.config.optimization.CoolingScheduleSpec
import ksl.app.config.optimization.EvaluationSpec
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.config.optimization.OptimizationProblemSpec
import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.app.config.optimization.OptimizationRunConfigurationJson
import ksl.app.config.optimization.RandomRestartSpec
import ksl.app.config.optimization.SolverSpec
import ksl.app.config.optimization.TemperatureSpec
import ksl.simopt.solvers.algorithms.CrossEntropySolver
import ksl.simulation.Model
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The solver specifications' range checks, which the validator makes so that a document with several faults
 * reports every one of them at its path, and the checks each algorithm makes of the problem.
 */
class SolverSpecChecksTest {

    private fun config(
        solver: SolverSpec,
        granularity: Double = 0.0,
        evaluation: EvaluationSpec = EvaluationSpec()
    ): OptimizationRunConfiguration =
        OptimizationRunConfiguration(
            model = ModelRunTemplate(
                modelReference = ModelReference.ByProviderId("SolverSpecChecksTest"),
                runParameters = Model("SolverSpecChecksTest", autoCSVReports = false).extractRunParameters()
            ),
            problem = OptimizationProblemSpec(
                objectiveResponseName = "cost",
                inputs = listOf(
                    OptimizationInputSpec(name = "x", lowerBound = 1.0, upperBound = 10.0, granularity = granularity),
                    OptimizationInputSpec(name = "y", lowerBound = 1.0, upperBound = 10.0, granularity = granularity)
                )
            ),
            solver = solver,
            evaluation = evaluation
        )

    private fun outOfRange(solver: SolverSpec, granularity: Double = 0.0): Set<String> =
        OptimizationConfigurationValidator.validate(config(solver, granularity)).errors
            .filter { it.code == "OUT_OF_RANGE" }
            .map { it.path }
            .toSet()

    @Test
    @DisplayName("A document with several faults reports each at its path")
    fun severalFaultsAreReportedTogether() {
        val spec = SolverSpec.StochasticHillClimbing(maxIterations = 0, streamNum = -1, replicationsPerEvaluation = 0)
        assertEquals(
            setOf("solver.maxIterations", "solver.streamNum", "solver.replicationsPerEvaluation"),
            outOfRange(spec)
        )
    }

    @Test
    @DisplayName("A document with a value out of range decodes, and the validator reports it")
    fun anOutOfRangeDocumentDecodes() {
        val text = OptimizationRunConfigurationJson.encode(
            config(SolverSpec.StochasticHillClimbing(maxIterations = 0, replicationsPerEvaluation = 5))
        )
        val decoded = OptimizationRunConfigurationJson.decode(text)
        val result = OptimizationConfigurationValidator.validate(decoded)
        assertTrue(result.errors.any { it.path == "solver.maxIterations" && it.code == "OUT_OF_RANGE" })
    }

    @Test
    @DisplayName("Simulated annealing's temperature, cooling schedule and stopping temperature are checked")
    fun annealingRangesAreChecked() {
        val spec = SolverSpec.SimulatedAnnealing(
            maxIterations = 5,
            replicationsPerEvaluation = 2,
            temperature = TemperatureSpec.AutoCalibrate(targetProbability = 1.5, sampleSize = 0),
            coolingSchedule = CoolingScheduleSpec.Exponential(initialTemperature = -1.0, coolingRate = 1.0),
            stoppingTemperature = 0.0
        )
        assertEquals(
            setOf(
                "solver.temperature.targetProbability",
                "solver.temperature.sampleSize",
                "solver.coolingSchedule.initialTemperature",
                "solver.coolingSchedule.coolingRate",
                "solver.stoppingTemperature"
            ),
            outOfRange(spec)
        )
    }

    @Test
    @DisplayName("A fixed temperature and a linear schedule are checked")
    fun fixedTemperatureAndLinearScheduleAreChecked() {
        val spec = SolverSpec.SimulatedAnnealing(
            maxIterations = 5,
            replicationsPerEvaluation = 2,
            temperature = TemperatureSpec.Fixed(temperature = Double.NaN),
            coolingSchedule = CoolingScheduleSpec.Linear(
                initialTemperature = 10.0,
                stoppingTemperature = 20.0,
                maxIterations = 0
            ),
            stoppingTemperature = 0.5
        )
        assertEquals(
            setOf(
                "solver.temperature.temperature",
                "solver.coolingSchedule.stoppingTemperature",
                "solver.coolingSchedule.maxIterations"
            ),
            outOfRange(spec)
        )
    }

    @Test
    @DisplayName("A logarithmic schedule's temperature is checked")
    fun logarithmicScheduleIsChecked() {
        val spec = SolverSpec.SimulatedAnnealing(
            maxIterations = 5,
            replicationsPerEvaluation = 2,
            coolingSchedule = CoolingScheduleSpec.Logarithmic(initialTemperature = Double.POSITIVE_INFINITY),
            stoppingTemperature = 0.5
        )
        assertEquals(setOf("solver.coolingSchedule.initialTemperature"), outOfRange(spec))
    }

    @Test
    @DisplayName("Cross-entropy's sampler, elite fraction and sample size are checked")
    fun crossEntropyRangesAreChecked() {
        val spec = SolverSpec.CrossEntropy(
            maxIterations = 5,
            replicationsPerEvaluation = 2,
            sampler = CESamplerSpec.Normal(meanSmoother = 0.0, sdSmoother = 1.5, coefficientOfVariationThreshold = 0.0),
            elitePct = 1.0,
            ceSampleSize = 0
        )
        assertEquals(
            setOf(
                "solver.sampler.meanSmoother",
                "solver.sampler.sdSmoother",
                "solver.sampler.coefficientOfVariationThreshold",
                "solver.elitePct",
                "solver.ceSampleSize"
            ),
            outOfRange(spec)
        )
    }

    @Test
    @DisplayName("A cross-entropy sample size below KSLCore's minimum is out of range")
    fun crossEntropySampleSizeHasKslCoresMinimum() {
        val minimum = CrossEntropySolver.defaultMinCESampleSize
        fun spec(size: Int) = SolverSpec.CrossEntropy(maxIterations = 5, replicationsPerEvaluation = 2, ceSampleSize = size)
        assertEquals(setOf("solver.ceSampleSize"), outOfRange(spec(minimum - 1)))
        assertEquals(emptySet(), outOfRange(spec(minimum)))
    }

    @Test
    @DisplayName("R-SPLINE's growth schedule is checked")
    fun rSplineRangesAreChecked() {
        val spec = SolverSpec.RSpline(
            maxIterations = 5,
            initialNumReps = 0,
            sampleSizeGrowthRate = Double.POSITIVE_INFINITY,
            maxNumReplications = -1
        )
        assertEquals(
            setOf("solver.initialNumReps", "solver.sampleSizeGrowthRate", "solver.maxNumReplications"),
            outOfRange(spec, granularity = 1.0)
        )
    }

    @Test
    @DisplayName("The restart counts are checked")
    fun restartRangesAreChecked() {
        val spec = SolverSpec.StochasticHillClimbing(
            maxIterations = 5,
            replicationsPerEvaluation = 2,
            randomRestart = RandomRestartSpec(maxNumRestarts = 0, concurrentRestarts = 0)
        )
        assertEquals(
            setOf("solver.randomRestart.maxNumRestarts", "solver.randomRestart.concurrentRestarts"),
            outOfRange(spec)
        )
    }

    @Test
    @DisplayName("R-SPLINE on inputs that are not integer-ordered gives KSLCore's reason")
    fun rSplineNeedsIntegerOrderedInputs() {
        val spec = SolverSpec.RSpline(
            maxIterations = 5,
            initialNumReps = 2,
            sampleSizeGrowthRate = 1.5,
            maxNumReplications = 10
        )
        val result = OptimizationConfigurationValidator.validate(config(spec, granularity = 0.5))
        val error = result.errors.single { it.code == "ALGORITHM_REQUIRES_INTEGER_ORDERED" }
        assertEquals("problem.inputs", error.path)
        assertTrue(error.message.contains("R-SPLINE") && error.message.contains("x"), error.message)
        assertTrue(OptimizationConfigurationValidator.validate(config(spec, granularity = 1.0)).isValid)
    }

    @Test
    @DisplayName("Every algorithm accepts concurrent restarts")
    fun everyAlgorithmAcceptsConcurrentRestarts() {
        val restarts = RandomRestartSpec(maxNumRestarts = 3, concurrentRestarts = 2)
        val specs = listOf(
            SolverSpec.StochasticHillClimbing(maxIterations = 5, replicationsPerEvaluation = 2, randomRestart = restarts),
            SolverSpec.SimulatedAnnealing(
                maxIterations = 5,
                replicationsPerEvaluation = 2,
                coolingSchedule = CoolingScheduleSpec.Exponential(initialTemperature = 100.0),
                stoppingTemperature = 0.001,
                randomRestart = restarts
            ),
            SolverSpec.CrossEntropy(maxIterations = 5, replicationsPerEvaluation = 2, randomRestart = restarts),
            SolverSpec.RSpline(
                maxIterations = 5,
                initialNumReps = 2,
                sampleSizeGrowthRate = 1.5,
                maxNumReplications = 10,
                randomRestart = restarts
            )
        )
        for (spec in specs) {
            val result = OptimizationConfigurationValidator.validate(config(spec, granularity = 1.0))
            assertTrue(result.isValid, "${spec::class.simpleName}: ${result.errors}")
        }
    }

    @Test
    @DisplayName("Concurrent restarts with parallel evaluation are refused")
    fun concurrentRestartsWithParallelEvaluationAreRefused() {
        val spec = SolverSpec.CrossEntropy(
            maxIterations = 5,
            replicationsPerEvaluation = 2,
            randomRestart = RandomRestartSpec(maxNumRestarts = 3, concurrentRestarts = 2)
        )
        val result = OptimizationConfigurationValidator.validate(
            config(spec, evaluation = EvaluationSpec(parallelEvaluation = true))
        )
        assertFalse(result.isValid)
        assertTrue(
            result.errors.any {
                it.path == "solver.randomRestart.concurrentRestarts" &&
                    it.code == "CONCURRENT_RESTARTS_PARALLEL_EVALUATION_CONFLICT"
            }
        )
    }
}

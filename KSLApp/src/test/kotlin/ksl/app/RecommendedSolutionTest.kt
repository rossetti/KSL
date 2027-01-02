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


package ksl.app

import ksl.app.config.ModelReference
import ksl.app.config.ModelRunTemplate
import ksl.app.config.optimization.ConfirmationSpec
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.config.optimization.OptimizationProblemSpec
import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.app.config.optimization.RandomRestartSpec
import ksl.app.config.optimization.SolverSpec
import ksl.app.optimization.results.ArtifactNames
import ksl.app.optimization.results.RunSummaryWriter
import ksl.app.session.RunResult
import ksl.examples.book.appendixD.GIGcQueue
import ksl.simopt.solvers.SolverAlgorithm
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.MapModelProvider
import ksl.simulation.Model
import ksl.simulation.ModelBuilderIfc
import ksl.simulation.ModelProviderIfc
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The recommended answer of a run, in its result and in its run folder. */
class RecommendedSolutionTest {

    private fun model(): Model {
        val model = Model(MODEL_ID, autoCSVReports = false)
        GIGcQueue(model, numServers = 1, name = "MM1Queue")
        model.numberOfReplications = 3
        model.lengthOfReplication = 50.0
        return model
    }

    private val provider: ModelProviderIfc = MapModelProvider(
        MODEL_ID,
        object : ModelBuilderIfc {
            override fun build(
                modelConfiguration: Map<String, String>?,
                experimentRunParameters: ExperimentRunParametersIfc?
            ): Model = model()
        }
    )

    private fun config(solver: SolverSpec): OptimizationRunConfiguration {
        val model = model()
        return OptimizationRunConfiguration(
            model = ModelRunTemplate(modelReference = ModelReference.ByProviderId(MODEL_ID), runParameters = model.extractRunParameters()),
            problem = OptimizationProblemSpec(
                modelIdentifier = MODEL_ID,
                objectiveResponseName = model.responseNames.first(),
                inputs = listOf(
                    OptimizationInputSpec(model.inputKeys().first(), lowerBound = 1.0, upperBound = 9.0, granularity = 1.0)
                )
            ),
            solver = solver
        )
    }

    private fun run(spec: SolverSpec, dir: Path): RunResult.OptimizationCompleted =
        KSLAppSession(provider).use { session ->
            assertIs<RunResult.OptimizationCompleted>(
                session.submit(RunSpec.Optimization(config(spec), dir)).awaitResultBlocking()
            )
        }

    @Test
    @DisplayName("ISC's clean-up winner is the recommended solution, with its interval, in the result and the files")
    fun iscRecommendsItsCleanUpWinner(@TempDir dir: Path) {
        val result = run(
            SolverSpec.Isc(maxIterations = 3, replicationsPerEvaluation = 2, maxLocalPhaseReplications = 60,
                maxCleanUpReplicationsPerSystem = 30),
            dir
        )
        assertEquals(SolverAlgorithm.ISC, result.algorithm)
        val interval = assertNotNull(result.recommendedSolutionInterval, "ISC gives its clean-up interval")
        // It differs only when it is another point; an interval alone does not make it differ.
        assertEquals(
            result.recommendedSolution.inputMap != result.bestSolution.bestSolutionSoFar.inputMap,
            result.recommendationDiffers
        )
        val summary = RunSummaryWriter.decode(Files.readString(dir.resolve(ArtifactNames.SUMMARY_TOML)))
        assertEquals("Isc", summary.algorithm)
        assertEquals(result.recommendedSolution.estimatedObjFncValue, summary.recommendedEstimatedObjective)
        assertEquals(interval.lowerLimit, summary.recommendedIntervalLower)
        assertEquals(interval.upperLimit, summary.recommendedIntervalUpper)
        assertEquals(HashMap(result.recommendedSolution.inputMap), summary.recommendedInputs)
        val csv = Files.readAllLines(dir.resolve(ArtifactNames.RECOMMENDED_SOLUTION_CSV))
        assertTrue(csv[0].endsWith("est_obj,pen_obj,ci_lower,ci_upper"), csv[0])
        assertTrue(csv[1].endsWith("${interval.lowerLimit},${interval.upperLimit}"), csv[1])
        assertTrue(Files.readString(dir.resolve(ArtifactNames.REPORT_HTML)).contains("Recommended solution"))
    }

    @Test
    @DisplayName("Concurrent restarts with confirmation recommend the confirmed winner and name the restarted algorithm")
    fun confirmedRestartsRecommendTheirWinner(@TempDir dir: Path) {
        val spec = SolverSpec.StochasticHillClimbing(
            maxIterations = 2, replicationsPerEvaluation = 1,
            randomRestart = RandomRestartSpec(maxNumRestarts = 3, concurrentRestarts = 3,
                confirmation = ConfirmationSpec(topK = 2, replicationsPerCandidate = 5))
        )
        val result = run(spec, dir)
        assertEquals(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING, result.algorithm)
        assertNull(result.recommendedSolutionInterval, "a confirmation gives a winner, not an interval")
        val confirmed = result.recommendedSolution
        // The confirmed winner was evaluated again with the confirmation's replications.
        assertTrue(confirmed.count >= 5, "the winner carries its confirmation replications; it has ${confirmed.count}")
        val csv = Files.readAllLines(dir.resolve(ArtifactNames.RECOMMENDED_SOLUTION_CSV))
        assertTrue(csv[1].endsWith(",,"), "no interval columns: ${csv[1]}")
    }

    @Test
    @DisplayName("Without a clean-up or a confirmation the recommended solution is the best observed")
    fun otherwiseTheBestObservedIsRecommended(@TempDir dir: Path) {
        val result = run(SolverSpec.StochasticHillClimbing(maxIterations = 2, replicationsPerEvaluation = 1), dir)
        assertEquals(HashMap(result.bestSolution.bestSolutionSoFar.inputMap), HashMap(result.recommendedSolution.inputMap))
        assertEquals(false, result.recommendationDiffers)
        assertEquals(SolverAlgorithm.STOCHASTIC_HILL_CLIMBING, result.algorithm)
    }

    private companion object {
        const val MODEL_ID = "RecommendedSolutionTest"
    }
}

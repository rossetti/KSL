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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ksl.app.config.ModelReference
import ksl.app.config.ModelRunTemplate
import ksl.app.config.optimization.OptimizationInputSpec
import ksl.app.config.optimization.OptimizationProblemSpec
import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.app.config.optimization.OptimizationSolverFactory
import ksl.app.config.optimization.RandomRestartSpec
import ksl.app.config.optimization.SolverSpec
import ksl.app.config.optimization.SolverTrackingSpec
import ksl.app.config.optimization.attachTo
import ksl.app.optimization.results.ArtifactNames
import ksl.app.optimization.results.OptimizationRunFiles
import ksl.app.orchestrator.OptimizationOrchestrator
import ksl.app.session.KSLRuntimeError
import ksl.app.session.RunEvent
import ksl.app.session.RunResult
import ksl.app.session.RunWarningType
import ksl.examples.book.appendixD.GIGcQueue
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.MapModelProvider
import ksl.simulation.Model
import ksl.simulation.ModelBuilderIfc
import ksl.simulation.ModelProviderIfc
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The session's optimization submit with a run folder: the trackers it attaches, the files the orchestrator writes
 * and when, and what a failed build returns.
 */
@Timeout(120)
class OptimizationRunFolderTest {

    private fun mm1Model(): Model {
        val model = Model(MODEL_ID, autoCSVReports = false)
        GIGcQueue(model, numServers = 1, name = "MM1Queue")
        model.numberOfReplications = 1
        model.lengthOfReplication = 20.0
        return model
    }

    private val provider: ModelProviderIfc = MapModelProvider(
        MODEL_ID,
        object : ModelBuilderIfc {
            override fun build(
                modelConfiguration: Map<String, String>?,
                experimentRunParameters: ExperimentRunParametersIfc?
            ): Model = mm1Model()
        }
    )

    private fun config(
        solver: SolverSpec,
        tracking: SolverTrackingSpec = SolverTrackingSpec(enableCsvTrace = true, csvFileName = "trace")
    ): OptimizationRunConfiguration {
        val model = mm1Model()
        return OptimizationRunConfiguration(
            model = ModelRunTemplate(
                modelReference = ModelReference.ByProviderId(MODEL_ID),
                runParameters = model.extractRunParameters()
            ),
            problem = OptimizationProblemSpec(
                modelIdentifier = MODEL_ID,
                objectiveResponseName = model.responseNames.first(),
                inputs = listOf(
                    OptimizationInputSpec(name = model.inputKeys().first(), lowerBound = 0.1, upperBound = 10.0)
                )
            ),
            solver = solver,
            tracking = tracking
        )
    }

    private fun climbing(maxIterations: Int = 3, randomRestart: RandomRestartSpec? = null) =
        SolverSpec.StochasticHillClimbing(
            maxIterations = maxIterations,
            replicationsPerEvaluation = 1,
            randomRestart = randomRestart
        )

    private fun files(dir: Path): Set<String> =
        if (!Files.isDirectory(dir)) emptySet()
        else Files.list(dir).use { stream -> stream.map { it.fileName.toString() }.toList().toSet() }

    @Test
    @DisplayName("A completed run's folder holds its files and its trace when the result settles")
    fun aCompletedRunHasItsFilesWhenTheResultSettles(@TempDir dir: Path) {
        val runFolder = dir.resolve("run-001")
        KSLAppSession(provider).use { session ->
            val result = session.submit(RunSpec.Optimization(config(climbing()), runFolder)).awaitResultBlocking()
            assertIs<RunResult.OptimizationCompleted>(result)
            val present = files(runFolder)
            for (name in listOf(
                ArtifactNames.SUMMARY_TOML, ArtifactNames.ITERATION_HISTORY_CSV,
                ArtifactNames.BEST_SOLUTION_CSV, ArtifactNames.REPORT_HTML, "trace.csv"
            )) {
                assertTrue(name in present, "$name missing; the folder holds $present")
            }
            assertTrue(Files.readString(runFolder.resolve(ArtifactNames.SUMMARY_TOML)).contains("COMPLETED"))
        }
    }

    @Test
    @DisplayName("A run with no run folder writes no files")
    fun aRunWithNoFolderWritesNothing(@TempDir dir: Path) {
        KSLAppSession(provider).use { session ->
            val result = session.submit(RunSpec.Optimization(config(climbing()))).awaitResultBlocking()
            assertIs<RunResult.OptimizationCompleted>(result)
            assertEquals(emptySet(), files(dir))
        }
    }

    @Test
    @DisplayName("Concurrent restarts submitted through the session write one trace per restart")
    fun concurrentRestartsThroughTheSessionAreTraced(@TempDir dir: Path) {
        val spec = climbing(maxIterations = 2, randomRestart = RandomRestartSpec(maxNumRestarts = 2, concurrentRestarts = 2))
        KSLAppSession(provider).use { session ->
            val result = session.submit(RunSpec.Optimization(config(spec), dir)).awaitResultBlocking()
            assertIs<RunResult.OptimizationCompleted>(result)
            for (name in listOf("trace.csv", "trace_restart_00.csv", "trace_restart_01.csv")) {
                assertTrue(Files.size(dir.resolve(name)) > 0, "$name must hold rows; the folder holds ${files(dir)}")
            }
        }
    }

    @Test
    @DisplayName("A solver that cannot be built returns a failed handle carrying KSLCore's message")
    fun aSolverThatCannotBeBuiltGivesItsMessage(@TempDir dir: Path) {
        // Unvalidated, so the build itself meets KSLCore's refusal of the sample size.
        val spec = SolverSpec.CrossEntropy(maxIterations = 2, replicationsPerEvaluation = 1, ceSampleSize = 5)
        KSLAppSession(provider).use { session ->
            val result = session.submit(RunSpec.Optimization(config(spec), dir), validate = false).awaitResultBlocking()
            val error = assertIs<KSLRuntimeError.ConfigurationError>(assertIs<RunResult.Failed>(result).error)
            assertTrue(error.message.contains("CE sample size"), error.message)
            assertEquals(emptySet(), files(dir), "nothing is written for a run that never started")
        }
    }

    @Test
    @DisplayName("Each iteration event carries the solver's own state")
    fun iterationEventsCarryTheSolversOwnState() {
        val spec = SolverSpec.CrossEntropy(maxIterations = 2, replicationsPerEvaluation = 1)
        KSLAppSession(provider).use { session ->
            val handle = session.submit(RunSpec.Optimization(config(spec, SolverTrackingSpec())))
            val iteration = runBlocking {
                withTimeout(60_000) { handle.events.first { it is RunEvent.IterationCompleted } }
            } as RunEvent.IterationCompleted
            val state = assertNotNull(iteration.solverSpecificState, "the cross-entropy solver reports its state")
            assertTrue(state.isNotEmpty())
            handle.awaitResultBlocking()
        }
    }

    @Test
    @DisplayName("A failed run's folder holds its summary when the result settles")
    fun aFailedRunHasItsSummaryWhenTheResultSettles(@TempDir dir: Path) {
        val config = config(climbing(maxIterations = 5))
        val solver = OptimizationSolverFactory(provider).build(config)
        solver.iterationEmitter.attach { snapshot ->
            check(snapshot.iterationNumber < 2) { "the model failed at iteration ${snapshot.iterationNumber}" }
        }
        val handle = OptimizationOrchestrator().submit(solver = solver, runFiles = OptimizationRunFiles(config, dir))
        assertIs<RunResult.Failed>(handle.awaitResultBlocking())
        val summary = Files.readString(dir.resolve(ArtifactNames.SUMMARY_TOML))
        assertTrue(summary.contains("FAILED"), summary)
        assertTrue(summary.contains("the model failed at iteration 2"), summary)
    }

    @Test
    @DisplayName("A cancelled run's folder holds its summary once the solver has stopped")
    fun aCancelledRunHasItsSummaryOnceTheSolverStops(@TempDir dir: Path) {
        val saved = ksl.simopt.solvers.algorithms.StochasticHillClimber.defaultNoImproveThresholdForSHC
        ksl.simopt.solvers.algorithms.StochasticHillClimber.defaultNoImproveThresholdForSHC = 100_000
        try {
            KSLAppSession(provider).use { session ->
                val handle = session.submit(RunSpec.Optimization(config(climbing(maxIterations = 100_000)), dir))
                runBlocking { withTimeout(60_000) { handle.events.first { it is RunEvent.IterationCompleted } } }
                handle.cancel("stopped by the test")
                assertIs<RunResult.Cancelled>(handle.awaitResultBlocking())
                val summary = dir.resolve(ArtifactNames.SUMMARY_TOML)
                val deadline = System.currentTimeMillis() + 30_000
                while (!Files.exists(summary) && System.currentTimeMillis() < deadline) Thread.sleep(50)
                val text = Files.readString(summary)
                assertTrue(text.contains("CANCELLED"), text)
                assertTrue(text.contains("stopped by the test"), text)
            }
        } finally {
            ksl.simopt.solvers.algorithms.StochasticHillClimber.defaultNoImproveThresholdForSHC = saved
        }
    }

    @Test
    @DisplayName("A result file that cannot be written is a warning before the end, and the run completes")
    fun aFileThatCannotBeWrittenIsAWarning(@TempDir dir: Path) {
        val notAFolder = Files.writeString(dir.resolve("occupied"), "a file, not a folder")
        val config = config(climbing(), SolverTrackingSpec())
        val solver = OptimizationSolverFactory(provider).build(config)
        val handle = OptimizationOrchestrator().submit(solver = solver, runFiles = OptimizationRunFiles(config, notAFolder))
        assertIs<RunResult.OptimizationCompleted>(handle.awaitResultBlocking())
        val events = handle.events.replayCache
        val warning = events.indexOfFirst {
            it is RunEvent.RunWarning && it.warning is RunWarningType.RunFileProblems
        }
        val end = events.indexOfFirst { it is RunEvent.RunCompleted }
        assertTrue(warning in 0 until end, "a file warning comes before the end; events: $events")
        val problems = ((events[warning] as RunEvent.RunWarning).warning as RunWarningType.RunFileProblems).messages
        assertTrue(problems.any { it.contains(ArtifactNames.SUMMARY_TOML) }, "$problems")
        assertFalse(Files.isDirectory(notAFolder))
    }

    @Test
    @DisplayName("A trace file that cannot be created is a warning, and the run completes with its result files")
    fun aTraceThatCannotBeCreatedIsAWarning(@TempDir dir: Path) {
        val config = config(climbing(), SolverTrackingSpec(enableCsvTrace = true, csvFileName = "absent/trace"))
        KSLAppSession(provider).use { session ->
            val handle = session.submit(RunSpec.Optimization(config, dir))
            assertIs<RunResult.OptimizationCompleted>(handle.awaitResultBlocking())
            val problems = handle.events.replayCache.filterIsInstance<RunEvent.RunWarning>()
                .map { it.warning }.filterIsInstance<RunWarningType.RunFileProblems>().flatMap { it.messages }
            assertTrue(problems.any { it.contains("trace.csv") }, "$problems")
            assertTrue(Files.exists(dir.resolve(ArtifactNames.SUMMARY_TOML)))
        }
    }

    @Test
    @DisplayName("A restart's trace that cannot be created is a warning before the end, and every restart still runs")
    fun aRestartTraceThatCannotBeCreatedIsAWarning(@TempDir dir: Path) {
        // A folder where the first restart's trace file would go.
        Files.createDirectories(dir.resolve("trace_restart_00.csv"))
        val spec = climbing(maxIterations = 2, randomRestart = RandomRestartSpec(maxNumRestarts = 2, concurrentRestarts = 2))
        KSLAppSession(provider).use { session ->
            val handle = session.submit(RunSpec.Optimization(config(spec), dir))
            val result = assertIs<RunResult.OptimizationCompleted>(handle.awaitResultBlocking())
            val events = handle.events.replayCache
            val end = events.indexOfFirst { it is RunEvent.RunCompleted }
            val problems = events.take(end).filterIsInstance<RunEvent.RunWarning>()
                .map { it.warning }.filterIsInstance<RunWarningType.RunFileProblems>().flatMap { it.messages }
            assertTrue(problems.any { it.contains("trace_restart_00.csv") }, "$problems")
            assertTrue(Files.size(dir.resolve("trace_restart_01.csv")) > 0)
            assertTrue(result.iterationHistory.isNotEmpty())
        }
    }

    private companion object {
        const val MODEL_ID = "OptimizationRunFolderTest"
    }
}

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

package ksl.app.orchestrator

import ksl.app.KSLAppSession
import ksl.app.optimization.results.LatestBestSnapshot
import ksl.app.optimization.results.OptimizationRunFiles
import ksl.app.optimization.results.ResultsStatus
import ksl.app.session.*
import io.github.oshai.kotlinlogging.KotlinLogging
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.SolverStateSnapshot
import ksl.simulation.SimulationDispatcher
import ksl.utilities.io.KSL
import ksl.utilities.observers.Emitter
import kotlinx.coroutines.*
import kotlin.time.Clock
import ksl.simulation.IterativeProcessIfc.EndingStatus

/**
 * Orchestrates a simulation-optimization run driven by a pre-configured [Solver].
 *
 * Low-level API note: application and UI code should prefer [KSLAppSession],
 * which owns scope lifecycle, validation, warning emission, and dispatch across
 * all supported run modes. This orchestrator remains public so lower-level
 * tests and advanced integrations can exercise optimization execution directly.
 *
 * Hooks [Solver.iterationEmitter] to emit one [RunEvent.IterationCompleted] per
 * solver iteration, carrying the best inputs and estimated objective value found
 * so far and the solver's own state. The full per-iteration [SolverStateSnapshot]
 * history is collected and returned in
 * [RunResult.OptimizationCompleted.iterationHistory] for convergence analysis.
 *
 * The returned [RunHandle] emits:
 * - one [RunEvent.IterationCompleted] after each solver iteration
 * - a terminal [RunEvent.RunCompleted] (or [RunEvent.RunFailed] or
 *   [RunEvent.RunCancelled])
 *
 * The resolved [RunResult] is [RunResult.OptimizationCompleted] carrying the
 * [OrchestratorSummary], the best [SolverStateSnapshot], and the full
 * iteration history.
 *
 * **The run's files.** When an [OptimizationRunFiles] is given, they are written
 * in this order:
 * - a completed run: after the solver stops and before the terminal event, so
 *   the files are in the folder when the result settles. A file that cannot be
 *   written is a [RunWarningType.RunFileProblems] warning, emitted before the
 *   terminal event, and the run still completes;
 * - a failed run: the same, with the summary of an incomplete run;
 * - a cancelled run: the cancellation settles first, as every capability's does,
 *   and the summary is written after it, once the solver has stopped. A file
 *   that cannot be written then is logged, since no event may follow the
 *   terminal one.
 *
 * **Thread note:** [Solver.runAllIterations] is synchronous and runs on the coroutine's thread.
 * Since [SimulationDispatcher.default] is IO-backed, blocking one thread while the solver runs
 * is acceptable.
 */
class OptimizationOrchestrator {

    /**
     * Submits the optimization problem for asynchronous execution.
     *
     * @param solver  the pre-configured solver (problem, model builder, and initial point
     *                already set)
     * @param runFiles the run's files, written as the run ends; null writes none
     * @param scope   coroutine scope that owns the orchestrator coroutine
     * @param preRunWarnings warnings emitted before the run starts
     * @return a [RunHandle] for observing progress and obtaining the result
     */
    @OptIn(DelicateCoroutinesApi::class)
    fun submit(
        solver: Solver,
        runFiles: OptimizationRunFiles? = null,
        scope: CoroutineScope = CoroutineScope(SimulationDispatcher.default + SupervisorJob()),
        preRunWarnings: List<RunWarningType> = emptyList()
    ): RunHandle {
        val runId = KSL.randomUUIDString()
        val lifecycle = runLifecycle(runId, replay = 128, extraBufferCapacity = 64)

        val job = scope.launch(SimulationDispatcher.default, CoroutineStart.ATOMIC) {
            if (!lifecycle.tryStart()) {
                // Cancelled before it started: nothing ran, so nothing is written.
                runFiles?.stopTrackers()
                return@launch
            }

            val beginTime = Clock.System.now()
            var iterConnection: Emitter.Connection? = null
            val iterationHistory = mutableListOf<SolverStateSnapshot>()
            var latestBest: LatestBestSnapshot? = null
            try {
                ensureActive()

                for (warning in preRunWarnings) {
                    lifecycle.emitProgress(RunEvent.RunWarning(warning))
                }

                lifecycle.emitProgress(
                    RunEvent.OptimizationRunStarted(
                        runId = runId,
                        modelIdentifier = solver.problemDefinition.modelIdentifier,
                        maxIterations = solver.maximumNumberIterations,
                        startTime = beginTime
                    )
                )

                iterConnection = solver.iterationEmitter.attach { snapshot: SolverStateSnapshot ->
                    // A cancel just before the solver initialized is cleared by that initialization; the
                    // solver's first snapshot comes after it, so the stop is asked again here.
                    if (!lifecycle.isActive) solver.stopIterations("the run was cancelled")
                    iterationHistory.add(snapshot)
                    val bestInputs = HashMap(snapshot.bestSolutionSoFar.inputMap)
                    latestBest = LatestBestSnapshot(
                        iteration = snapshot.iterationNumber,
                        estimatedObjective = snapshot.estimatedObjFncValue,
                        bestInputs = bestInputs
                    )
                    lifecycle.emitProgress(
                        RunEvent.IterationCompleted(
                            iteration = snapshot.iterationNumber,
                            bestInputs = bestInputs,
                            estimatedObjectiveValue = snapshot.estimatedObjFncValue,
                            solverSpecificState = snapshot.solverSpecificState
                        )
                    )
                }

                solver.runAllIterations()

                // Detect cancellation that arrived while the blocking solver call
                // was running (stopIterations() signals the solver to exit cleanly,
                // but the Job is still marked cancelled until we check here).
                ensureActive()

                val endTime = Clock.System.now()
                val completedIterations = solver.iterationCounter
                val summary = OrchestratorSummary(
                    runId = runId,
                    orchestratorName = solver.name,
                    totalItems = completedIterations,
                    completedItems = completedIterations,
                    failedItems = 0,
                    beginTime = beginTime,
                    endTime = endTime
                )
                val completedEvent =
                    RunEvent.RunCompleted(
                        RunSummary(
                            runId = runId,
                            modelIdentifier = solver.name,
                            experimentName = solver.name,
                            requestedReplications = completedIterations,
                            completedReplications = completedIterations,
                            endingStatus = EndingStatus.COMPLETED_ALL_STEPS,
                            beginTime = beginTime,
                            endTime = endTime
                        )
                    )
                val bestSnapshot = iterationHistory.lastOrNull()
                    ?: error("Solver completed but emitted no iteration snapshots")
                // The recommended answer is final once the solver has stopped.
                val result = RunResult.OptimizationCompleted(
                    summary = summary,
                    bestSolution = bestSnapshot,
                    iterationHistory = iterationHistory,
                    recommendedSolution = solver.recommendedSolution,
                    recommendedSolutionInterval = solver.recommendedSolutionInterval,
                    algorithm = (solver as? RandomRestartSolver)?.innerAlgorithm ?: solver.algorithm
                )
                runFiles?.let { files ->
                    emitFileProblems(lifecycle, files.writeCompleted(solver, result))
                }
                if (!lifecycle.complete(result, completedEvent)) {
                    // A cancel settled the run while its files were written: the folder says so too.
                    withContext(NonCancellable) {
                        val cancelled = lifecycle.result.await() as? RunResult.Cancelled
                        if (cancelled != null) {
                            runFiles?.writeIncomplete(
                                solver, ResultsStatus.CANCELLED, cancelled.reason, runId,
                                beginTime, Clock.System.now(), latestBest
                            )?.forEach { logger.warn { it } }
                        }
                    }
                }

            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    val reason = e.message ?: "Cancelled by user"
                    lifecycle.completeCancelled(reason)
                    // The solver has returned from its run, so it has stopped.
                    runFiles?.let { files ->
                        val problems = files.writeIncomplete(
                            solver, ResultsStatus.CANCELLED, reason, runId,
                            beginTime, Clock.System.now(), latestBest
                        )
                        problems.forEach { logger.warn { it } }
                    }
                }
                throw e
            } catch (e: Exception) {
                withContext(NonCancellable) {
                    runFiles?.let { files ->
                        val problems = files.writeIncomplete(
                            solver, ResultsStatus.FAILED, e.message ?: e::class.simpleName, runId,
                            beginTime, Clock.System.now(), latestBest
                        )
                        emitFileProblems(lifecycle, problems)
                    }
                    val error = KSLRuntimeError.ExecutiveError(0.0, 0, e)
                    lifecycle.completeFailed(error)
                }
            } finally {
                iterConnection?.let { solver.iterationEmitter.detach(it) }
                runFiles?.stopTrackers()
            }
        }

        return RunHandleImpl(
            lifecycle, job,
            onCancelHook = { reason -> runCatching { solver.stopIterations(reason) } }
        )
    }

    private fun emitFileProblems(lifecycle: RunLifecycle, problems: List<String>) {
        if (problems.isNotEmpty()) {
            lifecycle.emitProgress(RunEvent.RunWarning(RunWarningType.RunFileProblems(problems)))
        }
    }

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}

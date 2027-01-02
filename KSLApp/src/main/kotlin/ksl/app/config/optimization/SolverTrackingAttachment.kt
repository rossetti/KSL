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

package ksl.app.config.optimization

import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.trackers.AbstractNestedSolverStateTracker
import ksl.simopt.solvers.trackers.AbstractSolverStateTracker
import ksl.simopt.solvers.trackers.ConsoleSolverStateTracker
import ksl.simopt.solvers.trackers.CsvSolverStateTracker
import ksl.simopt.solvers.trackers.NestedConsoleSolverStateTracker
import ksl.simopt.solvers.trackers.NestedCsvSolverStateTracker
import java.nio.file.Files
import java.nio.file.Path
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Handle to every tracker attached to a single solver run.
 *
 * Returned by `SolverTrackingSpec.attachTo`.  The caller retains the
 * handle for the lifetime of the run and invokes [stopAll] once the run
 * has ended, so the trackers release their files and detach from the
 * solver.
 *
 * Two lists are kept because KSLCore's tracker base classes,
 * `ksl.simopt.solvers.trackers.AbstractSolverStateTracker` and
 * `ksl.simopt.solvers.trackers.AbstractNestedSolverStateTracker`, do not
 * share an ancestor; both have a `stopTracking()` that [stopAll] calls.
 *
 * @property size total number of attached trackers; useful for tests
 *           and diagnostics
 */
class SolverTrackerHandles internal constructor(
    private val singleTrackers: List<AbstractSolverStateTracker>,
    private val nestedTrackers: List<AbstractNestedSolverStateTracker>,
    private val lateTrackers: Queue<AbstractSolverStateTracker> = ConcurrentLinkedQueue(),
    private val problems: Queue<String> = ConcurrentLinkedQueue()
) {
    /**
     *  Detach every attached tracker.  Safe to call more than once:
     *  KSLCore's `stopTracking()` ignores a tracker already stopped.
     *
     *  Includes trackers attached lazily during the run (the per-restart
     *  trackers of a concurrent random-restart run, created on worker
     *  threads as each restart's solver comes into existence).
     */
    fun stopAll() {
        singleTrackers.forEach { it.stopTracking() }
        nestedTrackers.forEach { it.stopTracking() }
        lateTrackers.forEach { it.stopTracking() }
    }

    /** Total count of attached trackers (including lazily attached ones). */
    val size: Int get() = singleTrackers.size + nestedTrackers.size + lateTrackers.size

    /**
     *  One message for each tracker that could not be attached, in the order
     *  the failures happened. A failure before the run is known when
     *  `attachTo` returns; a concurrent restart's failure is added as the
     *  restart starts.
     */
    val warnings: List<String> get() = problems.toList()
}

/**
 * Attach every tracker requested by this [SolverTrackingSpec] to
 * [solver].
 *
 * | Solver | CSV trace | Console trace |
 * |---|---|---|
 * | plain | one [CsvSolverStateTracker] | [ConsoleSolverStateTracker] |
 * | restarts, one at a time | one [NestedCsvSolverStateTracker] over the outer and the restarting solver | [NestedConsoleSolverStateTracker] |
 * | restarts, concurrent | a [CsvSolverStateTracker] on the outer solver, plus `<stem>_restart_NN.csv` per restart | [ConsoleSolverStateTracker] on the outer solver |
 *
 * Concurrent restarts run solvers that KSLCore makes on worker threads, so
 * each restart's tracker is attached through
 * `RandomRestartSolver.innerSolverDecorator`. The attacher chains onto the
 * decorator it finds, calling that one first: the solver factory's
 * decorator configures each restart's solver, and then it is traced. Each
 * call touches only its own restart's solver and opens only its own file.
 *
 * Every attached tracker has its `experimentName` set to
 * [SolverTrackingSpec.experimentLabel] before `startTracking()` is called,
 * so the value is stamped on every row in its `ExperimentName` column.
 *
 * The CSV file is `<stem>.csv` in [runDirectory], where `stem` is
 * [SolverTrackingSpec.csvFileName] when set and [defaultFileName]
 * otherwise, as `ksl.app.optimization.paths.OptimizationPaths.traceFilePath`
 * gives it. The run folder is created when a CSV trace is asked for and it
 * does not exist.
 *
 * Attaching is best effort: a tracker that cannot be attached, or whose
 * file cannot be created, is reported in [SolverTrackerHandles.warnings],
 * and the others are still attached. Each trace file is created as its
 * tracker is attached.
 *
 * @param solver the live solver instance to attach trackers to
 * @param runDirectory the folder the CSV trace files are written in
 * @param defaultFileName invoked only when
 *        [SolverTrackingSpec.csvFileName] is `null`; should return a
 *        bare file stem (no extension, no path)
 * @return a [SolverTrackerHandles] holding every attached tracker, so the
 *         caller can detach them with [SolverTrackerHandles.stopAll] at the
 *         end of the run, and the warnings of those that failed
 */
fun SolverTrackingSpec.attachTo(
    solver: Solver,
    runDirectory: Path,
    defaultFileName: () -> String
): SolverTrackerHandles {
    val single = mutableListOf<AbstractSolverStateTracker>()
    val nested = mutableListOf<AbstractNestedSolverStateTracker>()
    val late = ConcurrentLinkedQueue<AbstractSolverStateTracker>()
    val problems = ConcurrentLinkedQueue<String>()
    val restarts = solver as? RandomRestartSolver
    val label = experimentLabel

    if (enableCsvTrace) {
        val stem = csvFileName ?: defaultFileName()
        val file = runDirectory.resolve("$stem.csv")
        try {
            Files.createDirectories(runDirectory)
            createTraceFile(file)
            if (restarts != null && !restarts.isConcurrentMode) {
                val tracker = NestedCsvSolverStateTracker(
                    macroSolver = restarts,
                    microSolver = restarts.restartingSolver,
                    outputFile = file.toFile()
                )
                tracker.experimentName = label
                tracker.startTracking()
                nested += tracker
            } else {
                val tracker = CsvSolverStateTracker(solver = solver, outputFile = file.toFile())
                tracker.experimentName = label
                tracker.startTracking()
                single += tracker
            }
            if (restarts != null && restarts.isConcurrentMode) {
                val earlier = restarts.innerSolverDecorator
                restarts.innerSolverDecorator = { innerSolver, restartIndex ->
                    earlier?.invoke(innerSolver, restartIndex)
                    val innerFile = runDirectory.resolve("${stem}_restart_%02d.csv".format(restartIndex))
                    try {
                        createTraceFile(innerFile)
                        val tracker = CsvSolverStateTracker(solver = innerSolver, outputFile = innerFile.toFile())
                        tracker.experimentName = label
                        tracker.startTracking()
                        late.add(tracker)
                    } catch (e: Exception) {
                        problems.add(traceProblem(innerFile, e))
                    }
                }
            }
        } catch (e: Exception) {
            problems.add(traceProblem(file, e))
        }
    }

    if (enableConsoleTrace) {
        try {
            if (restarts != null && !restarts.isConcurrentMode) {
                val tracker = NestedConsoleSolverStateTracker(
                    macroSolver = restarts,
                    microSolver = restarts.restartingSolver
                )
                tracker.experimentName = label
                tracker.startTracking()
                nested += tracker
            } else {
                val tracker = ConsoleSolverStateTracker(solver)
                tracker.experimentName = label
                tracker.startTracking()
                single += tracker
            }
        } catch (e: Exception) {
            problems.add("The console trace could not be attached: ${e.message ?: e::class.simpleName}")
        }
    }

    return SolverTrackerHandles(single, nested, late, problems)
}

/**
 * Creates [file] empty, or empties it, so a trace that cannot be written is found when it is attached: a CSV
 * tracker opens its file only when the solver starts, and a failure there would end the run.
 */
private fun createTraceFile(file: Path) {
    Files.newOutputStream(file).close()
}

private fun traceProblem(file: Path, e: Exception): String =
    "The trace file $file could not be written: ${e.message ?: e::class.simpleName}"

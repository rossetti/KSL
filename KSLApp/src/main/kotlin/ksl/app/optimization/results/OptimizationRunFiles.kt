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


package ksl.app.optimization.results

import ksl.app.config.optimization.OptimizationRunConfiguration
import ksl.app.config.optimization.SolverTrackerHandles
import ksl.app.session.RunResult
import ksl.simopt.solvers.Solver
import java.nio.file.Path
import kotlin.time.Instant

/**
 * The files of one optimization run: the document, the run folder they are written in, and the trackers attached
 * for the run. The orchestrator calls it as the run ends, so the files are in the folder when the result settles;
 * `ksl.app.orchestrator.OptimizationOrchestrator` gives the order for each ending.
 *
 * Writing is best effort. Each function returns one message for each file it could not write, and never throws.
 * Its messages also name each trace problem that came up during the run (a concurrent restart's trace that could
 * not be created); those known when the run files were made were reported before the run.
 *
 * @property config the document the run was built from
 * @property runDirectory the folder the files are written in
 */
class OptimizationRunFiles(
    val config: OptimizationRunConfiguration,
    val runDirectory: Path,
    private val trackers: SolverTrackerHandles? = null
) {

    /** How many tracker problems were known, and reported, when the run files were made. */
    private val reportedTrackerProblems = trackers?.warnings?.size ?: 0

    /** Detaches the run's trackers, so their files are complete. Safe to call more than once. */
    fun stopTrackers() {
        runCatching { trackers?.stopAll() }
    }

    /** The tracker problems that came up after the run files were made. */
    private fun laterTrackerProblems(): List<String> =
        trackers?.warnings?.drop(reportedTrackerProblems) ?: emptyList()

    /**
     * Stops the trackers and writes a completed run's files: the summary, the iteration history, the best
     * solution, the convergence plot and the report.
     *
     * @param solver the solver, which has stopped
     * @param result the run's result
     * @return one message for each file not written
     */
    fun writeCompleted(solver: Solver, result: RunResult.OptimizationCompleted): List<String> {
        stopTrackers()
        val solverResult = solver.solverResult
            ?: return laterTrackerProblems() +
                "The result files in $runDirectory could not be written: the solver gave no result."
        return laterTrackerProblems() + try {
            val written = ResultsArtifactWriter.writeCompleted(
                config = config,
                result = result,
                solverResult = solverResult,
                solverInstance = solver,
                runDir = runDirectory
            )
            buildList {
                if (!written.summaryTomlWritten) add(notWritten(ArtifactNames.SUMMARY_TOML))
                if (!written.iterationHistoryCsvWritten) add(notWritten(ArtifactNames.ITERATION_HISTORY_CSV))
                if (!written.bestSolutionCsvWritten) add(notWritten(ArtifactNames.BEST_SOLUTION_CSV))
                if (!written.recommendedSolutionCsvWritten) add(notWritten(ArtifactNames.RECOMMENDED_SOLUTION_CSV))
                if (!written.convergencePngWritten) add(notWritten(ArtifactNames.CONVERGENCE_PNG))
                if (!written.reportHtmlWritten) add(notWritten(ArtifactNames.REPORT_HTML))
            }
        } catch (e: Exception) {
            listOf("The result files in $runDirectory could not be written: ${e.message ?: e::class.simpleName}")
        }
    }

    /**
     * Stops the trackers and writes the summary of a run that was cancelled or failed, with its latest best.
     *
     * @param solver the solver, which has stopped, or null when it is not known
     * @param status how the run ended
     * @param reason why it ended, or null
     * @param runId the run's identifier
     * @param begin when the run started
     * @param end when the run ended
     * @param latestBest the latest best the run reported, or null when no iteration finished
     * @return one message for each file not written
     */
    fun writeIncomplete(
        solver: Solver?,
        status: ResultsStatus,
        reason: String?,
        runId: String,
        begin: Instant,
        end: Instant,
        latestBest: LatestBestSnapshot?
    ): List<String> {
        stopTrackers()
        return laterTrackerProblems() + try {
            val written = ResultsArtifactWriter.writeIncomplete(
                config = config,
                status = status,
                runId = runId,
                startTimeIso = begin.toString(),
                endTimeIso = end.toString(),
                elapsedMillis = (end - begin).inWholeMilliseconds,
                latestBest = latestBest,
                statusReason = reason,
                runDir = runDirectory,
                solverInstance = solver
            )
            if (written.summaryTomlWritten) emptyList() else listOf(notWritten(ArtifactNames.SUMMARY_TOML))
        } catch (e: Exception) {
            listOf(
                "The summary ${runDirectory.resolve(ArtifactNames.SUMMARY_TOML)} could not be written: " +
                    (e.message ?: e::class.simpleName)
            )
        }
    }

    private fun notWritten(name: String) = "The file ${runDirectory.resolve(name)} could not be written."
}

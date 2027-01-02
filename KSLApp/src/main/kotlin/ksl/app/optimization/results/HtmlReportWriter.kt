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
import ksl.app.optimization.formatObjective
import ksl.app.session.RunResult
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.SolverResult
import ksl.utilities.io.plotting.ConvergencePlot
import ksl.utilities.io.plotting.ConvergencePlotBuilder
import ksl.utilities.io.report.dsl.report
import ksl.utilities.io.report.extensions.solverConfiguration
import ksl.utilities.io.report.extensions.solverResult
import ksl.utilities.io.report.writeHtml
import java.nio.file.Files
import java.nio.file.Path

/**
 *  HTML report writer for a finished optimization run.
 *
 *  Built on the framework's
 *  [ksl.utilities.io.report.dsl.ReportBuilder] DSL and the
 *  simulation-optimization-aware
 *  [ksl.utilities.io.report.extensions.solverResult] / `solver(...)`
 *  extensions.  These already render:
 *  - **Run Summary** — solver, problem, termination, total iterations,
 *    execution time
 *  - **Evaluator Metrics** — evaluator calls, design points evaluated,
 *    replications (requested / oracle / cached), cache savings %
 *  - **Initial / Current / Best Solution** sub-sections, each with a
 *    decision-variable table, the objective-function statistics
 *    (count, average, std dev, 95% half-width), and response-constraint
 *    estimates when present.
 *
 *  Around that substrate-rendered body the writer adds:
 *  - The interactive [ConvergencePlot] (zoomable, hover-aware) via
 *    the DSL's `plot(...)` primitive — the HTML renderer embeds the
 *    lets-plot JS fragment so the report is fully interactive in a
 *    browser.
 *  - A compact 5-column iteration-metrics table.  Per-iteration
 *    decision-variable values intentionally live in
 *    `iteration_history.csv` rather than the report so the document
 *    stays compact when problems have many decision variables.
 *
 *  Renders through [writeHtml] with the framework's built-in CSS so
 *  the styling matches reports produced by other KSL apps.
 *
 *  Substrate-level API — usable by any UI shell.
 */
object HtmlReportWriter {

    /**
     *  Write the report to [path] using a captured [SolverResult].
     *
     *  The caller is responsible for capturing the [SolverResult]
     *  *before* the live `Solver` reference is cleared — the
     *  substrate's `Solver.solverResult` property is only meaningful
     *  while the `Solver` instance is reachable.
     */
    fun write(
        config: OptimizationRunConfiguration,
        runResult: RunResult.OptimizationCompleted,
        solverResult: SolverResult,
        solverInstance: Solver,
        path: Path
    ): Boolean = try {
        Files.createDirectories(path.parent)
        val analysisName = config.output.analysisName
        val convergencePlot = ConvergencePlotBuilder.buildPlot(runResult.iterationHistory)

        val doc = report("SimOpt results — $analysisName") {
            paragraph("Run output directory: ${path.parent}")

            // The solver's answer first; the best observed follows when it is not the same solution.
            section("Recommended solution") {
                val recommended = runResult.recommendedSolution
                val interval = runResult.recommendedSolutionInterval
                val best = runResult.bestSolution
                val names = config.problem?.inputs?.map { it.name } ?: recommended.inputMap.keys.toList()
                val rows = mutableListOf(
                    listOf("Recommended") + names.map { recommended.inputMap[it]?.toString() ?: "" } + listOf(
                        formatObjective(recommended.estimatedObjFncValue),
                        formatObjective(recommended.penalizedObjFncValue),
                        interval?.let { "[${formatObjective(it.lowerLimit)}, ${formatObjective(it.upperLimit)}]" } ?: ""
                    )
                )
                if (runResult.recommendationDiffers) {
                    rows += listOf("Best observed") +
                        names.map { best.bestSolutionSoFar.inputMap[it]?.toString() ?: "" } + listOf(
                            formatObjective(best.estimatedObjFncValue),
                            formatObjective(best.penalizedObjFncValue),
                            ""
                        )
                }
                if (runResult.recommendationDiffers) {
                    paragraph(
                        "The solver recommends a solution other than the best it observed during the search; " +
                            "both are shown."
                    )
                }
                dataTable(
                    headers = listOf("solution") + names + listOf("est obj", "pen obj", "interval"),
                    rows = rows,
                    caption = "Recommended solution"
                )
            }

            // Convergence — interactive lets-plot fragment.  We
            // wrap it in its own section so the HTML renderer's
            // per-section plot cap doesn't suppress anything else.
            if (convergencePlot != null) {
                section("Convergence") {
                    plot(convergencePlot, caption = "Best estimated objective vs. iteration")
                }
            }

            // Configuration that produced the result.  Substrate
            // extension iterates Solver.configurationProperties in
            // insertion order (base fields first, then subclass
            // fields, then innerSolver.* for RandomRestartSolver).
            section("Solver configuration") {
                solverConfiguration(solverInstance)
            }

            // Substrate-rendered solver summary, evaluator metrics,
            // and per-solution detail tables (decision variables +
            // objective stats with 95% half-widths + response
            // estimates).
            solverResult(solverResult, caption = "Solver results")

            // Iteration metrics — 5 fixed columns; per-iteration
            // input columns live in iteration_history.csv.
            section("Iteration metrics") {
                paragraph(
                    "Per-iteration decision-variable values live in iteration_history.csv " +
                        "alongside this report; only the five metric columns appear here."
                )
                dataTable(
                    headers = listOf("iteration", "oracle calls", "replications",
                        "est obj", "pen obj"),
                    rows = runResult.iterationHistory.map { snap ->
                        listOf(
                            snap.iterationNumber.toString(),
                            snap.numOracleCalls.toString(),
                            snap.numReplicationsRequested.toString(),
                            formatObjective(snap.estimatedObjFncValue),
                            formatObjective(snap.penalizedObjFncValue)
                        )
                    },
                    caption = "Iteration metrics"
                )
            }
        }
        doc.writeHtml(path)
        true
    } catch (_: Throwable) {
        false
    }

}

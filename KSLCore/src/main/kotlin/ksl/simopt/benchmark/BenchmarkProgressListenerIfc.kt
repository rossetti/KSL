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

package ksl.simopt.benchmark

import ksl.simopt.solvers.concurrent.MemberStatus

/**
 * Hears a [BenchmarkExperiment] make progress, for a progress bar or a log. Every method does nothing by default, so an
 * implementation overrides only what it reports. Run and problem events come on the thread that called `run()`; cell
 * events come on the worker thread that runs the cell, so an implementation that handles them must be safe to call from
 * several threads at once. A listener that throws is logged and the study goes on: progress reporting cannot fail a
 * study.
 *
 * A run stopped before it began sends no events.
 */
interface BenchmarkProgressListenerIfc {

    /**
     * The run begins.
     *
     * @param experimentName the experiment's name
     * @param totalCells the cells this pass will run: those of every problem not already recorded
     * @param skippedProblems the problems the result sink already holds for an unfinished run of this experiment,
     * which this pass skips
     */
    fun runStarted(experimentName: String, totalCells: Int, skippedProblems: Set<String>) {}

    /**
     * A problem's cells are about to be launched.
     *
     * @param problemName the problem's name
     * @param numCells the problem's cells: solver cases times the macro-replications this experiment runs
     */
    fun problemStarted(problemName: String, numCells: Int) {}

    /**
     * A cell's solver is about to run. Called on the worker thread that runs the cell.
     *
     * @param problemName the problem's name
     * @param cellLabel the cell's label, as its run record carries it
     */
    fun cellStarted(problemName: String, cellLabel: String) {}

    /**
     * A cell has ended. Called on the worker thread that ran the cell. A cell running when a stop arrives finishes
     * completed, since it ran; one not yet started finishes stopped before start, without a call to [cellStarted].
     *
     * @param problemName the problem's name
     * @param cellLabel the cell's label, as its run record carries it
     * @param status how the cell ended
     */
    fun cellFinished(problemName: String, cellLabel: String, status: MemberStatus) {}

    /**
     * A problem has ended.
     *
     * @param problemName the problem's name
     * @param recorded true when the problem's result was kept (and passed to the result sink, if any); false when a
     * stop interrupted it, so it is not recorded and a resumed run redoes it
     */
    fun problemFinished(problemName: String, recorded: Boolean) {}

    /**
     * The run has ended, completed or stopped. Not called when the run ends by throwing.
     *
     * @param experimentName the experiment's name
     * @param completedCells the cells of this pass that ran to an end, completed or failed, including those of a
     * problem a stop interrupted
     * @param wasStopped true when a stop ended the run before every problem was recorded
     */
    fun runFinished(experimentName: String, completedCells: Int, wasStopped: Boolean) {}
}

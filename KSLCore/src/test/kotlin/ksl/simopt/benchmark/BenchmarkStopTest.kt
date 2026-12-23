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

import ksl.simopt.benchmark.BenchmarkFixtures.callsContinuedAfter
import ksl.simopt.benchmark.BenchmarkFixtures.shcCase
import ksl.simopt.benchmark.BenchmarkFixtures.sphereProblem
import ksl.simopt.benchmark.io.BenchmarkResultsDb
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.concurrent.MemberEvaluatorFactoryIfc
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 *  A stop ends a benchmark study between problems' records: the problem it interrupts is not recorded, no cell is left
 *  running, and the sink's record stays unfinished so the next run resumes from the interrupted problem.
 */
@Timeout(120)
class BenchmarkStopTest {

    @TempDir
    lateinit var tempDir: Path

    private val openDatabases = mutableListOf<AutoCloseable>()

    @AfterEach
    fun closeOpenDatabases() {
        openDatabases.forEach { runCatching { it.close() } }
        openDatabases.clear()
    }

    private val problemNames = listOf("sphereA", "sphereB", "sphereC")

    /** This test's sphere calls, so cells left running by another test cannot move it. */
    private val responseCalls = AtomicLong(0)

    private fun experiment(
        sink: BenchmarkResultSink?,
        millisPerCall: Long = 0,
        budget: Int = 60,
        decorator: ((Solver, String, String, Int) -> Unit)? = null
    ) = BenchmarkExperiment(
        name = "stopExp",
        problems = problemNames.map { sphereProblem(it, millisPerCall = millisPerCall, calls = responseCalls) },
        solverCases = listOf(shcCase("shc")),
        macroReplications = 2,
        replicationBudgetPerRun = budget,
        captureIterationTraces = true,
        numWorkers = 2,
        resultSink = sink,
        cellSolverDecorator = decorator
    )

    /** A run on [db] that stops itself as the first cell of the second problem starts. */
    private fun stoppedRun(db: BenchmarkResultsDb): Pair<BenchmarkExperiment, BenchmarkSummary> {
        val holder = AtomicReference<BenchmarkExperiment>()
        val e = experiment(db) { _, problem, _, _ ->
            if (problem == "sphereB") holder.get().stop("enough")
        }
        holder.set(e)
        return e to e.run()
    }

    private fun db(file: String) = BenchmarkResultsDb(file, tempDir).also { openDatabases += it }

    @Test
    @DisplayName("A stop during the second problem returns the first, records only it, and leaves the record unfinished")
    fun stopDuringTheSecondProblem() {
        val db = db("stopped.db")
        val (e, summary) = stoppedRun(db)
        assertTrue(summary.wasStopped)
        assertEquals(listOf("sphereA"), summary.problemResults.map { it.problemName })
        assertEquals(summary.allRuns.map { it.cellLabel }.toSet(), summary.traces.keys) {
            "the summary's traces are those of the recorded problems, not of the interrupted one"
        }
        assertEquals(setOf("sphereA"), db.completedProblems("stopExp"))
        assertTrue(db.experiments().single().endTime.isEmpty()) { "the record must stay unfinished" }
        assertFalse(e.isRunning)
        assertFalse(e.isStopRequested) { "the flag is cleared when run() returns" }
    }

    @Test
    @DisplayName("The next run resumes from the interrupted problem, and the study equals an uninterrupted one")
    fun theNextRunResumes() {
        val db = db("resumed.db")
        val (e, _) = stoppedRun(db)
        val resumed = experiment(db).run()
        assertFalse(resumed.wasStopped)
        assertEquals(listOf("sphereB", "sphereC"), resumed.problemResults.map { it.problemName })
        assertFalse(db.experiments().single().endTime.isEmpty())
        val whole = db("whole.db")
        experiment(whole).run()
        fun results(d: BenchmarkResultsDb) = d.runs().associate { it.cellLabel to Pair(it.bestObjective, it.numReplicationsRequested) }
        assertEquals(results(whole), results(db))
        // the same instance can run again after a stop
        assertFalse(e.isRunning)
    }

    @Test
    @DisplayName("A stop during a problem's confirmation lets it finish, then records nothing of that problem")
    fun stopDuringConfirmation() {
        val db = db("confirming.db")
        val holder = AtomicReference<BenchmarkExperiment>()
        // the confirmation evaluator is the one created after every cell of the study: index cells
        val cells = 2
        val first = sphereProblem("sphereA", calls = responseCalls)
        val stopping = ProblemCase(
            name = first.name,
            problemDefinitionFactory = first.problemDefinitionFactory,
            evaluatorFactoryProvider = { pd ->
                val inner = first.evaluatorFactoryProvider(pd)
                object : MemberEvaluatorFactoryIfc by inner {
                    override fun createEvaluator(memberIndex: Int): EvaluatorIfc {
                        if (memberIndex == cells) holder.get().stop("stopped during confirmation")
                        return inner.createEvaluator(memberIndex)
                    }
                }
            }
        )
        val e = BenchmarkExperiment(
            name = "confirmingExp",
            problems = listOf(stopping, sphereProblem("sphereB", calls = responseCalls)),
            solverCases = listOf(shcCase("shc")),
            macroReplications = cells,
            replicationBudgetPerRun = 60,
            numWorkers = 2,
            resultSink = db
        )
        holder.set(e)
        val summary = e.run()
        assertTrue(summary.wasStopped)
        assertTrue(summary.problemResults.isEmpty())
        assertTrue(db.completedProblems("confirmingExp").isEmpty())
    }

    @Test
    @DisplayName("A stop before run() makes that run return at once, having done nothing")
    fun stopBeforeRun() {
        val db = db("early.db")
        val e = experiment(db)
        e.stop()
        assertTrue(e.isStopRequested)
        val before = responseCalls.get()
        val summary = e.run()
        assertTrue(summary.wasStopped)
        assertTrue(summary.problemResults.isEmpty())
        assertEquals(before, responseCalls.get())
        assertTrue(db.experiments().isEmpty()) { "nothing is recorded" }
        assertFalse(e.isStopRequested)
    }

    @Test
    @DisplayName("No cell is still running when a stopped run returns")
    fun noCellRunsAfterAStop() {
        val holder = AtomicReference<BenchmarkExperiment>()
        // long cells, so the stop lands while both workers are evaluating
        val e = experiment(sink = null, millisPerCall = 1, budget = 4000) { _, problem, _, repNum ->
            if (problem == "sphereA" && repNum == 2) Thread { Thread.sleep(100); holder.get().stop() }.start()
        }
        holder.set(e)
        val summary = e.run()
        assertTrue(summary.wasStopped)
        assertFalse(callsContinuedAfter(responseCalls, responseCalls.get())) { "a cell went on evaluating after run() returned" }
    }

    @Test
    @DisplayName("A caller interrupted while waiting for its cells leaves no cell running")
    fun anInterruptedCallerLeavesNoCellRunning() {
        val started = CountDownLatch(1)
        val e = experiment(sink = null, millisPerCall = 1, budget = 4000) { _, _, _, _ -> started.countDown() }
        val failure = AtomicReference<Throwable>()
        val caller = Thread { runCatching { e.run() }.onFailure { failure.set(it) } }
        caller.start()
        assertTrue(started.await(30, TimeUnit.SECONDS))
        Thread.sleep(100)
        caller.interrupt()
        caller.join(60_000)
        assertFalse(caller.isAlive)
        assertTrue(failure.get() != null) { "an interrupted run ends by throwing" }
        assertFalse(callsContinuedAfter(responseCalls, responseCalls.get())) { "a cell went on evaluating after run() threw" }
        assertFalse(e.isRunning)
    }
}

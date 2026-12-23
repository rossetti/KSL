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

import ksl.simopt.benchmark.BenchmarkFixtures.shcCase
import ksl.simopt.benchmark.BenchmarkFixtures.sphereProblem
import ksl.simopt.benchmark.io.BenchmarkResultsDb
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A summary that need not hold the whole study, and a run per call on one instance. */
@Timeout(120)
class BenchmarkRetainResultsTest {

    @TempDir
    lateinit var tempDir: Path

    private val openDatabases = mutableListOf<AutoCloseable>()

    @AfterEach
    fun closeOpenDatabases() {
        openDatabases.forEach { runCatching { it.close() } }
        openDatabases.clear()
    }

    private fun experiment(
        name: String,
        sink: BenchmarkResultSink?,
        retainResults: Boolean = true,
        decorator: ((ksl.simopt.solvers.Solver, String, String, Int) -> Unit)? = null
    ) = BenchmarkExperiment(
        name = name,
        problems = listOf(sphereProblem("sphereA"), sphereProblem("sphereB")),
        solverCases = listOf(shcCase("shc")),
        macroReplications = 2,
        replicationBudgetPerRun = 40,
        captureIterationTraces = true,
        numWorkers = 2,
        resultSink = sink,
        cellSolverDecorator = decorator,
        retainResults = retainResults
    )

    @Test
    @DisplayName("Without retained results the summary is empty and the sink holds every run and trace")
    fun theSinkHoldsEverything() {
        val db = BenchmarkResultsDb("lean.db", tempDir).also { openDatabases += it }
        val summary = experiment("leanExp", db, retainResults = false).run()
        assertTrue(summary.problemResults.isEmpty())
        assertTrue(summary.traces.isEmpty())
        assertEquals(setOf("sphereA", "sphereB"), db.problems().map { it.problemName }.toSet())
        assertEquals(4, db.runs().size)
        assertEquals(4, db.traces().map { it.runId }.toSet().size)
    }

    @Test
    @DisplayName("Omitting results without a sink is refused, and canOmitResults predicts it")
    fun omittingWithoutASinkIsRefused() {
        assertFalse(BenchmarkExperiment.canOmitResults(null))
        val e = assertThrows<IllegalArgumentException> { experiment("noSinkExp", null, retainResults = false) }
        assertTrue(e.message!!.contains("retainResults")) { e.message }
    }

    @Test
    @DisplayName("A run's summary holds only its own pass's traces, not those of an earlier run on the instance")
    fun eachRunHoldsItsOwnTraces() {
        val db = BenchmarkResultsDb("passes.db", tempDir).also { openDatabases += it }
        var stopOnce = true
        lateinit var e: BenchmarkExperiment
        e = experiment("passesExp", db) { _, problem, _, _ ->
            if (problem == "sphereB" && stopOnce) { stopOnce = false; e.stop() }
        }
        val first = e.run()
        assertTrue(first.wasStopped)
        assertTrue(first.traces.keys.all { it.startsWith("sphereA_") }) { first.traces.keys.toString() }
        // the second pass resumes with sphereB alone; sphereA's traces from the first pass must not reappear
        val second = e.run()
        assertEquals(listOf("sphereB"), second.problemResults.map { it.problemName })
        assertEquals(second.allRuns.map { it.cellLabel }.toSet(), second.traces.keys)
    }

    @Test
    @DisplayName("Without retained results, each problem's traces leave the experiment once the sink has them")
    fun tracesAreDroppedAsTheRunGoes() {
        val db = BenchmarkResultsDb("dropped.db", tempDir).also { openDatabases += it }
        val e = experiment("droppedExp", db, retainResults = false)
        e.run()
        // read the private map: each problem's traces are dropped once recorded, so none is left at the end
        val tracesField = BenchmarkExperiment::class.java.getDeclaredField("myTraces").apply { isAccessible = true }
        assertEquals(0, (tracesField.get(e) as Map<*, *>).size)
        assertEquals(4, db.traces().map { it.runId }.toSet().size) { "the sink has every cell's trace" }
    }

    @Test
    @DisplayName("run() while running is refused, and isRunning says so")
    fun runWhileRunningIsRefused() {
        val inCell = CountDownLatch(1)
        val release = CountDownLatch(1)
        val e = experiment("busyExp", null) { _, _, _, _ ->
            inCell.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        val runner = Thread { e.run() }
        runner.start()
        assertTrue(inCell.await(30, TimeUnit.SECONDS))
        assertTrue(e.isRunning)
        val refusal = assertThrows<IllegalStateException> { e.run() }
        assertTrue(refusal.message!!.contains("busyExp")) { refusal.message }
        release.countDown()
        runner.join(60_000)
        assertFalse(e.isRunning)
    }
}

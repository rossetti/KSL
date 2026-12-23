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
import ksl.simopt.solvers.concurrent.MemberStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.Collections

/** The progress events a benchmark study sends: their counts, order and threads. */
@Timeout(120)
class BenchmarkProgressTest {

    /** Records every event as a line, with whether it came on the thread that called run(). */
    private class Recorder(private val runThread: Thread) : BenchmarkProgressListenerIfc {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val cellEventsOnRunThread: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun runStarted(experimentName: String, totalCells: Int, skippedProblems: Set<String>) {
            events.add("runStarted $totalCells $skippedProblems")
        }

        override fun problemStarted(problemName: String, numCells: Int) {
            check(Thread.currentThread() == runThread)
            events.add("problemStarted $problemName $numCells")
        }

        override fun cellStarted(problemName: String, cellLabel: String) {
            if (Thread.currentThread() == runThread) cellEventsOnRunThread.add(cellLabel)
            events.add("cellStarted $problemName $cellLabel")
        }

        override fun cellFinished(problemName: String, cellLabel: String, status: MemberStatus) {
            if (Thread.currentThread() == runThread) cellEventsOnRunThread.add(cellLabel)
            events.add("cellFinished $problemName $cellLabel $status")
            // a listener that throws does not fail the study
            throw IllegalStateException("listener failure")
        }

        override fun problemFinished(problemName: String, recorded: Boolean) {
            events.add("problemFinished $problemName $recorded")
        }

        override fun runFinished(experimentName: String, completedCells: Int, wasStopped: Boolean) {
            events.add("runFinished $completedCells $wasStopped")
        }
    }

    @Test
    @DisplayName("Each problem sends its start, one start and finish per cell on worker threads, then its finish")
    fun eventsInOrder() {
        val recorder = Recorder(Thread.currentThread())
        val summary = BenchmarkExperiment(
            name = "progressExp",
            problems = listOf(sphereProblem("sphereA"), sphereProblem("sphereB")),
            solverCases = listOf(shcCase("shc1"), shcCase("shc2")),
            macroReplications = 3,
            replicationBudgetPerRun = 40,
            numWorkers = 2,
            progressListener = recorder
        ).run()
        assertFalse(summary.wasStopped)
        assertEquals(2, summary.problemResults.size) { "a throwing listener must not fail the study" }
        val events = recorder.events.toList()
        assertEquals("runStarted 12 []", events.first())
        assertEquals("runFinished 12 false", events.last())
        assertTrue(recorder.cellEventsOnRunThread.isEmpty()) { "cell events come on worker threads" }
        for (problem in listOf("sphereA", "sphereB")) {
            val start = events.indexOf("problemStarted $problem 6")
            val end = events.indexOf("problemFinished $problem true")
            assertTrue(start in 0 until end) { "$problem: $events" }
            val inside = events.subList(start + 1, end)
            assertEquals(6, inside.count { it.startsWith("cellStarted $problem ") })
            assertEquals(6, inside.count { it.startsWith("cellFinished $problem ") && it.endsWith("COMPLETED") })
            assertEquals(12, inside.size) { "only this problem's cell events lie between its start and finish" }
        }
    }

    @Test
    @DisplayName("A stopped study reports the interrupted problem as not recorded and the run as stopped")
    fun aStoppedStudy() {
        val recorder = Recorder(Thread.currentThread())
        lateinit var e: BenchmarkExperiment
        e = BenchmarkExperiment(
            name = "stoppedProgressExp",
            problems = listOf(sphereProblem("sphereA"), sphereProblem("sphereB")),
            solverCases = listOf(shcCase("shc1")),
            macroReplications = 3,
            replicationBudgetPerRun = 40,
            numWorkers = 1,
            progressListener = recorder,
            cellSolverDecorator = { _, problem, _, _ -> if (problem == "sphereB") e.stop() }
        )
        val summary = e.run()
        assertTrue(summary.wasStopped)
        val events = recorder.events.toList()
        assertTrue("problemFinished sphereA true" in events)
        assertTrue("problemFinished sphereB false" in events)
        // the stop comes from the first cell's set-up, so the runner skips that cell too: none of sphereB's starts
        assertEquals(3, events.count { it.startsWith("cellFinished sphereB") && it.endsWith("STOPPED_BEFORE_START") })
        assertEquals(0, events.count { it.startsWith("cellStarted sphereB") })
        assertEquals("runFinished 3 true", events.last())
    }

    @Test
    @DisplayName("A run stopped before it began sends no events")
    fun noEventsBeforeTheStart() {
        val recorder = Recorder(Thread.currentThread())
        val e = BenchmarkExperiment(
            name = "earlyStopExp",
            problems = listOf(sphereProblem("sphereA")),
            solverCases = listOf(shcCase("shc1")),
            macroReplications = 1,
            replicationBudgetPerRun = 40,
            progressListener = recorder
        )
        e.stop()
        e.run()
        assertTrue(recorder.events.isEmpty())
    }
}

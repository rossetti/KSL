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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Every refusal of the experiment's constructor can be had, as a message, without constructing one. */
class BenchmarkConfigurationProblemsTest {

    private val problems = listOf(sphereProblem("sphereA"))
    private val cases = listOf(shcCase("shc"))

    /** Each bad configuration, with the word its refusal must name. */
    private val badConfigurations: List<Pair<String, () -> List<String>>> = listOf(
        "name" to { BenchmarkExperiment.configurationProblems(" ", problems, cases, 1, replicationBudgetPerRun = 10) },
        "problem case" to { BenchmarkExperiment.configurationProblems("e", emptyList(), cases, 1, replicationBudgetPerRun = 10) },
        "sphereA" to { BenchmarkExperiment.configurationProblems("e", problems + problems, cases, 1, replicationBudgetPerRun = 10) },
        "solver case" to { BenchmarkExperiment.configurationProblems("e", problems, emptyList(), 1, replicationBudgetPerRun = 10) },
        "shc" to { BenchmarkExperiment.configurationProblems("e", problems, cases + cases, 1, replicationBudgetPerRun = 10) },
        "macroReplications" to { BenchmarkExperiment.configurationProblems("e", problems, cases, 0, 1..1, replicationBudgetPerRun = 10) },
        "macroReplicationRange" to { BenchmarkExperiment.configurationProblems("e", problems, cases, 2, 2..3, replicationBudgetPerRun = 10) },
        "replicationBudgetPerRun" to { BenchmarkExperiment.configurationProblems("e", problems, cases, 1, replicationBudgetPerRun = 0) },
        "verificationReplications" to { BenchmarkExperiment.configurationProblems("e", problems, cases, 1, replicationBudgetPerRun = 10, verificationReplications = 0) },
        "numWorkers" to { BenchmarkExperiment.configurationProblems("e", problems, cases, 1, replicationBudgetPerRun = 10, numWorkers = 0) },
        "captureSolverState" to { BenchmarkExperiment.configurationProblems("e", problems, cases, 1, replicationBudgetPerRun = 10, captureSolverState = true) },
        "retainResults" to { BenchmarkExperiment.configurationProblems("e", problems, cases, 1, replicationBudgetPerRun = 10, retainResults = false) }
    )

    @Test
    @DisplayName("Each bad value is listed once, by a message naming it")
    fun eachRefusalIsListed() {
        for ((word, check) in badConfigurations) {
            val refusals = check()
            assertEquals(1, refusals.size) { "$word: $refusals" }
            assertTrue(refusals.single().contains(word)) { "$word: ${refusals.single()}" }
        }
        assertTrue(BenchmarkExperiment.configurationProblems("e", problems, cases, 1, replicationBudgetPerRun = 10).isEmpty())
    }

    @Test
    @DisplayName("Several bad values are all listed, and the constructor's message contains each")
    fun theConstructorReportsThemAll() {
        val refusals = BenchmarkExperiment.configurationProblems("e", problems, cases, 0, 1..1, replicationBudgetPerRun = 0, numWorkers = 0)
        assertEquals(3, refusals.size) { refusals.toString() }
        val e = assertThrows<IllegalArgumentException> {
            BenchmarkExperiment(name = "e", problems = problems, solverCases = cases, macroReplications = 0,
                macroReplicationRange = 1..1, replicationBudgetPerRun = 0, numWorkers = 0)
        }
        for (refusal in refusals) assertTrue(e.message!!.contains(refusal)) { e.message }
    }
}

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

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.elementNames
import ksl.simopt.solvers.SolverAlgorithm
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SolverRegistryTest {

    /** The serial names of the specification classes, read from the sealed serializer. */
    @OptIn(ExperimentalSerializationApi::class)
    private fun serialNames(): Set<String> =
        SolverSpec.serializer().descriptor.getElementDescriptor(1).elementNames.toSet()

    @Test
    @DisplayName("Every specification class has one entry, labeled with its serial name")
    fun everySpecificationHasOneEntry() {
        assertEquals(serialNames(), SolverRegistry.entries.map { it.label }.toSet())
        assertEquals(SolverRegistry.entries.size, SolverRegistry.entries.map { it.specClass }.toSet().size)
    }

    @Test
    @DisplayName("The algorithms are listed in KSLCore's order, one entry each")
    fun algorithmsFollowKslCoreOrder() {
        val algorithms = SolverRegistry.algorithms
        assertEquals(algorithms.sortedBy { it.ordinal }, algorithms)
        assertEquals(algorithms.size, algorithms.toSet().size)
        assertTrue(algorithms.all { it.supportsConcurrentRestarts })
    }

    @Test
    @DisplayName("Each default specification is of its entry's class and names the entry's algorithm")
    fun defaultSpecificationsMatchTheirEntries() {
        for (entry in SolverRegistry.entries) {
            val spec = entry.defaultSpec(12, 7)
            assertTrue(entry.accepts(spec), entry.label)
            assertEquals(entry.algorithm, spec.algorithm, entry.label)
            assertEquals(12, spec.maxIterations, entry.label)
            assertSame(entry, SolverRegistry.entryFor(spec))
            assertSame(entry, SolverRegistry.entryFor(entry.algorithm))
            assertSame(entry, SolverRegistry.entryForLabel(entry.label))
        }
    }

    @Test
    @DisplayName("The replications per evaluation are read for every algorithm that has them")
    fun replicationsAreReadForEveryAlgorithmThatHasThem() {
        for (entry in SolverRegistry.entries) {
            val reps = entry.replicationsPerEvaluation(entry.defaultSpec(12, 7))
            if (entry.algorithm == SolverAlgorithm.R_SPLINE) assertNull(reps) else assertEquals(7, reps, entry.label)
        }
    }

    @Test
    @DisplayName("An algorithm the suite does not offer has no entry")
    fun anAlgorithmNotOfferedHasNoEntry() {
        assertNull(SolverRegistry.entryFor(SolverAlgorithm.COMPASS))
        assertNull(SolverRegistry.entryForLabel("compass"))
    }

    @Test
    @DisplayName("An entry refuses another class's specification")
    fun anEntryRefusesAnotherSpecification() {
        val annealing = SolverRegistry.entryFor(SolverAlgorithm.SIMULATED_ANNEALING)!!
        val climbing = SolverSpec.StochasticHillClimbing(maxIterations = 5, replicationsPerEvaluation = 2)
        assertThrows<IllegalArgumentException> { annealing.replicationsPerEvaluation(climbing) }
    }

    @Test
    @DisplayName("Replacing the shared settings keeps each algorithm's own settings")
    fun sharedSettingsAreReplacedAndTheRestKept() {
        val restart = RandomRestartSpec(maxNumRestarts = 4, concurrentRestarts = 2)
        val start = mapOf("x" to 1.5)
        for (entry in SolverRegistry.entries) {
            val original = entry.defaultSpec(maxIterations = 7, replicationsPerEvaluation = 3)
            val replaced = original.withCommonSettings(
                maxIterations = 20, streamNum = 4, name = "mine", startingPoint = start, randomRestart = restart
            )
            assertEquals(entry.algorithm, replaced.algorithm)
            assertEquals(20, replaced.maxIterations)
            assertEquals(4, replaced.streamNum)
            assertEquals("mine", replaced.name)
            assertEquals(start, replaced.startingPoint)
            assertEquals(restart, replaced.randomRestart)
            val back = replaced.withCommonSettings(
                maxIterations = original.maxIterations, streamNum = original.streamNum, name = original.name,
                startingPoint = original.startingPoint, randomRestart = original.randomRestart
            )
            assertEquals(original, back, "${entry.label} keeps its own settings")
        }
    }
}

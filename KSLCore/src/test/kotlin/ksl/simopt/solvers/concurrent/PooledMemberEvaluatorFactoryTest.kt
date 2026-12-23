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

package ksl.simopt.solvers.concurrent

import ksl.examples.general.simopt.BuildLKModel
import ksl.examples.general.simopt.makeLKInventoryModelProblemDefinition
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.Model
import ksl.simulation.ModelBuilderIfc
import ksl.utilities.Interval
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  A model that does not fit its problem fails every member that would use it, with a message
 *  naming what is missing, and can be found before any member runs.
 */
class PooledMemberEvaluatorFactoryTest {

    /** The inventory problem, asking for a response the inventory model does not have. */
    private fun misfitProblem(): ProblemDefinition {
        val pd = ProblemDefinition(
            problemName = "MisfitProblem",
            modelIdentifier = "LKInventoryModel",
            objFnResponseName = "NoSuchResponse",
            inputNames = listOf("Inventory.orderQuantity", "Inventory.reorderPoint"),
        )
        pd.inputVariable(name = "Inventory.orderQuantity", interval = Interval(1.0, 100.0), granularity = 1.0)
        pd.inputVariable(name = "Inventory.reorderPoint", interval = Interval(1.0, 100.0), granularity = 1.0)
        return pd
    }

    private fun shc(pd: ProblemDefinition) = SolverFactoryIfc { evaluator, _, name ->
        StochasticHillClimber(pd, evaluator, maximumIterations = 2, replicationsPerEvaluation = 2, name = name)
    }

    @Test
    @DisplayName("Every member fails with a message naming the missing response")
    fun everyMemberFails() {
        val pd = misfitProblem()
        val runner = ConcurrentSolverRunner(
            problemDefinition = pd,
            tasks = (1..3).map { SolverMemberTask(shc(pd), "m$it") },
            evaluatorFactory = PooledMemberEvaluatorFactory(pd, BuildLKModel),
            numWorkers = 1
        )
        runner.launchAll()
        val results = runner.awaitAllMembers()
        runner.shutdown()
        for (result in results) {
            assertEquals(MemberStatus.FAILED, result.status, result.label)
            assertTrue(result.error?.message?.contains("NoSuchResponse") == true, "${result.label}: ${result.error?.message}")
        }
    }

    @Test
    @DisplayName("checkModel names the misfit before any member runs, and finds nothing wrong with a fitting model")
    fun checkModelBeforeRunning() {
        val misfit = PooledMemberEvaluatorFactory(misfitProblem(), BuildLKModel)
        val message = misfit.checkModel()
        assertTrue(message?.contains("NoSuchResponse") == true, message)
        val pd = makeLKInventoryModelProblemDefinition()
        assertNull(PooledMemberEvaluatorFactory(pd, BuildLKModel).checkModel())
    }

    @Test
    @DisplayName("The problem names the missing inputs and responses of a model")
    fun problemNamesWhatIsMissing() {
        val model = BuildLKModel.build(null, null)
        assertNull(makeLKInventoryModelProblemDefinition().modelCompatibilityProblem(model))
        val message = misfitProblem().modelCompatibilityProblem(model)!!
        assertTrue(message.contains("NoSuchResponse"), message)
        assertTrue(!misfitProblem().validateProblemDefinition(model))
    }

    /** Builds the inventory model and counts the builds. */
    private class CountingBuilder : ModelBuilderIfc {
        val builds = AtomicInteger(0)
        override fun build(modelConfiguration: Map<String, String>?, experimentRunParameters: ExperimentRunParametersIfc?): Model {
            builds.incrementAndGet()
            return BuildLKModel.build(modelConfiguration, experimentRunParameters)
        }
    }

    @Test
    @DisplayName("checkModel's model serves the first member; after a failed check no member builds another")
    fun checkModelKeepsItsModelAndItsAnswer() {
        val fitting = CountingBuilder()
        val factory = PooledMemberEvaluatorFactory(makeLKInventoryModelProblemDefinition(), fitting)
        assertNull(factory.checkModel())
        factory.createEvaluator(0)
        assertEquals(1, fitting.builds.get()) { "the checked model serves the first member" }
        assertNull(factory.checkModel())
        assertEquals(1, fitting.builds.get()) { "a second check returns the remembered answer" }

        val misfitBuilder = CountingBuilder()
        val misfit = PooledMemberEvaluatorFactory(misfitProblem(), misfitBuilder)
        val message = misfit.checkModel()!!
        val e = assertThrows<IllegalArgumentException> { misfit.createEvaluator(0) }
        assertEquals(message, e.message)
        assertEquals(1, misfitBuilder.builds.get()) { "a member after a failed check builds no model" }
    }
}

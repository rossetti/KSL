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

import ksl.simopt.evaluator.ResponseFunctionBuilderIfc
import ksl.simopt.evaluator.ResponseFunctionIfc
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import java.util.concurrent.atomic.AtomicLong

/**
 *  Small synthetic problems and solver cases for the benchmark tests of stopping, progress, retained
 *  results and configuration checks. A sphere's response function counts its calls on a counter the test
 *  supplies, so the test can see whether any of its cells is still evaluating, and can be slowed so a stop
 *  lands while cells run.
 */
internal object BenchmarkFixtures {

    const val OBJ = "objFn"

    fun sphereProblem(
        name: String,
        dimension: Int = 2,
        millisPerCall: Long = 0,
        calls: AtomicLong = AtomicLong(0)
    ): ProblemCase {
        val inputNames = (1..dimension).map { "x$it" }
        val function = ResponseFunctionBuilderIfc { streamProvider ->
            val stream = streamProvider.rnStream(1)
            ResponseFunctionIfc { inputs ->
                calls.incrementAndGet()
                if (millisPerCall > 0) Thread.sleep(millisPerCall)
                val sum = inputNames.sumOf { n -> val v = inputs.getValue(n); v * v }
                mapOf(OBJ to sum + 0.1 * stream.randU01())
            }
        }
        return ProblemCase(
            name = name,
            problemDefinitionFactory = {
                val pd = ProblemDefinition(
                    problemName = name,
                    modelIdentifier = name,
                    objFnResponseName = OBJ,
                    inputNames = inputNames
                )
                for (inputName in inputNames) {
                    pd.inputVariable(inputName, -10.0, 10.0, 0.0)
                }
                pd
            },
            evaluatorFactoryProvider = { pd -> FunctionMemberEvaluatorFactory(pd, function) }
        )
    }

    fun shcCase(label: String, repsPerEvaluation: Int = 5): SolverCase = SolverCase(
        label = label,
        solverFactory = BenchmarkSolverFactoryIfc { pd, evaluator, _, name ->
            StochasticHillClimber(pd, evaluator, maximumIterations = 1, replicationsPerEvaluation = repsPerEvaluation, name = name)
        }
    )

    /** Waits a while, then says whether [calls] moved on from [sinceCount], as it does while a cell still evaluates. */
    fun callsContinuedAfter(calls: AtomicLong, sinceCount: Long, quietMillis: Long = 300): Boolean {
        Thread.sleep(quietMillis)
        return calls.get() != sinceCount
    }
}

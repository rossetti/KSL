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

package ksl.simopt.doc

import ksl.examples.general.simopt.BuildLKModel
import ksl.examples.general.simopt.makeLKInventoryModelProblemDefinition
import ksl.simopt.benchmark.BenchmarkExperiment
import ksl.simopt.benchmark.BenchmarkProgressListenerIfc
import ksl.simopt.benchmark.ProblemCase
import ksl.simopt.benchmark.SolverCase
import ksl.simopt.benchmark.io.BenchmarkResultsDb
import ksl.simopt.evaluator.Evaluator
import ksl.simopt.solvers.FixedReplicationsPerEvaluation
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.SolverAlgorithm
import ksl.simopt.solvers.SolverResult
import ksl.simopt.solvers.algorithms.CENormalSampler
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.simopt.solvers.concurrent.MemberStatus
import ksl.simopt.solvers.concurrent.PooledMemberEvaluatorFactory
import ksl.simulation.SimulationDispatcher
import java.util.concurrent.atomic.AtomicInteger

/**
 *  Compile-only host for the code blocks of the sections of `docs/guides/ksl-simopt.md` and
 *  `docs/guides/ksl-simopt-benchmark.md` that `SimoptGuideSnippetsTest` checks. Each function body is a
 *  block as the guide shows it, so compiling this file proves those blocks use real public API. It is not
 *  run.
 */
@Suppress("UNUSED_VARIABLE", "unused")
internal class SimoptGuideSnippets(private val problem: ProblemDefinition) {

    /** From the section "...choose an algorithm a problem allows". */
    fun simoptGuideBlock1() {
        for (algorithm in SolverAlgorithm.entries) {
            val reason = algorithm.problemRequirementMessage(problem)
            println("${algorithm.displayName}: ${reason ?: "can solve this problem"}")
        }
        val allowed = SolverAlgorithm.entries.filter { it.canSolve(problem) }
        val restart = Solver.createRandomRestartStochasticHillClimberSolver(problem, BuildLKModel)
        println("${restart.innerAlgorithm} restarted, $allowed allowed")
    }

    /** From the section "...build a solver on an evaluator you already have". */
    fun simoptGuideBlock2() {
        val shared = Evaluator.createProblemEvaluator(problemDefinition = problem, modelBuilder = BuildLKModel)
        val ga = Solver.createGeneticAlgorithmSolver(problem, shared, populationSize = 30)
        ga.runAllIterations()
        val pso = Solver.createParticleSwarmSolver(problem, shared, swarmSize = 20)
        pso.runAllIterations()
    }

    /** From the section "...build a solver on an evaluator you already have". */
    fun simoptGuideBlock3() {
        val evaluator = Evaluator.createProblemEvaluator(problem, BuildLKModel)
        val solver = StochasticHillClimber(
            problem, evaluator,
            maximumIterations = 100,
            replicationsPerEvaluation = FixedReplicationsPerEvaluation(50)
        )
    }

    /** From the section "...restart any algorithm concurrently". */
    fun simoptGuideBlock4() {
        val restarts = Solver.createRandomRestartCrossEntropySolver(
            problemDefinition = problem,
            modelBuilder = BuildLKModel,
            maxNumRestarts = 8,
            concurrentRestarts = 4,
            ceSamplerFactory = { p -> CENormalSampler(p) }
        )
        restarts.runAllIterations()
        println(restarts.recommendedSolution.asString())
    }

    /** From the section "...read the recommended answer". */
    fun simoptGuideBlock5() {
        val isc = Solver.createISCSolver(problemDefinition = problem, modelBuilder = BuildLKModel)
        isc.runAllIterations()
        println("best seen   = ${isc.bestSolution.asString()}")
        println("recommended = ${isc.recommendedSolution.asString()}")
        println("interval    = ${isc.recommendedSolutionInterval}")
        val completed = isc.solverResult as? SolverResult.Completed
        println(completed?.recommendedSolution?.inputMap)
    }
}

/** As above, for the benchmark guide's blocks, which share a study's problems, solver cases and database. */
@Suppress("UNUSED_VARIABLE", "unused")
internal class BenchmarkGuideSnippets(
    private val problems: List<ProblemCase>,
    private val solverCases: List<SolverCase>,
    private val db: BenchmarkResultsDb,
    private val problem: ProblemDefinition = makeLKInventoryModelProblemDefinition()
) {

    /** From the section "7.2". */
    fun benchmarkGuideBlock1() {
        val experiment = BenchmarkExperiment(
            name = "study",
            problems = problems,
            solverCases = solverCases,
            macroReplications = 10,
            replicationBudgetPerRun = 2000,
            resultSink = db
        )
        // a Stop button's handler, called on another thread while run() works
        val onStopClicked = { experiment.stop("stopped by the user") }
        val summary = experiment.run()
        if (summary.wasStopped) {
            println("stopped after ${summary.problemResults.size} problems; run it again to resume")
        }
    }

    /** From the section "7.3". */
    fun benchmarkGuideBlock2() {
        val done = AtomicInteger(0)
        val progress = object : BenchmarkProgressListenerIfc {
            override fun runStarted(experimentName: String, totalCells: Int, skippedProblems: Set<String>) {
                println("$experimentName: $totalCells cells to run, skipping $skippedProblems")
            }

            override fun cellFinished(problemName: String, cellLabel: String, status: MemberStatus) {
                println("${done.incrementAndGet()} cells done; $cellLabel $status")
            }
        }
        val observed = BenchmarkExperiment(
            name = "observed",
            problems = problems,
            solverCases = solverCases,
            macroReplications = 10,
            replicationBudgetPerRun = 2000,
            progressListener = progress
        )
    }

    /** From the section "7.4". */
    fun benchmarkGuideBlock3() {
        check(BenchmarkExperiment.canOmitResults(db))
        val lean = BenchmarkExperiment(
            name = "lean",
            problems = problems,
            solverCases = solverCases,
            macroReplications = 10,
            replicationBudgetPerRun = 2000,
            captureIterationTraces = true,
            resultSink = db,
            retainResults = false
        )
    }

    /** From the section "7.5". */
    fun benchmarkGuideBlock4() {
        val shared = BenchmarkExperiment(
            name = "shared",
            problems = problems,
            solverCases = solverCases,
            macroReplications = 10,
            replicationBudgetPerRun = 2000,
            numWorkers = 4,
            dispatcher = SimulationDispatcher.default
        )
    }

    /** From the section "7.6". */
    fun benchmarkGuideBlock5() {
        val refusals = BenchmarkExperiment.configurationProblems(
            name = "study",
            problems = problems,
            solverCases = solverCases,
            macroReplications = 10,
            replicationBudgetPerRun = 0
        )
        refusals.forEach { println(it) }
    }

    /** From the section "7.6". */
    fun benchmarkGuideBlock6() {
        val factory = PooledMemberEvaluatorFactory(problem, BuildLKModel)
        val misfit = factory.checkModel()
        check(misfit == null) { misfit ?: "" }
    }
}

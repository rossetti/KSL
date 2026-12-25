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

package ksl.simopt.solvers

import ksl.examples.general.simopt.BuildLKModel
import ksl.examples.general.simopt.makeLKInventoryModelProblemDefinition
import ksl.simopt.cache.SolutionCacheIfc
import ksl.simopt.evaluator.EstimatedResponse
import ksl.simopt.evaluator.EvaluationRequest
import ksl.simopt.evaluator.Evaluator
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.ModelInputs
import ksl.simopt.evaluator.Solution
import ksl.simopt.evaluator.SubStreamsExhaustedException
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.simopt.solvers.algorithms.isc.CompassSolver
import ksl.simopt.solvers.algorithms.isc.ISCSolver
import ksl.simopt.solvers.algorithms.isc.IscTestSupport
import ksl.simopt.solvers.algorithms.isc.NichingGeneticAlgorithmSolver
import ksl.simopt.solvers.concurrent.ConcurrentRunOptions
import ksl.simopt.solvers.concurrent.ConcurrentSolverRunner
import ksl.simopt.solvers.concurrent.ConfirmationOptions
import ksl.simopt.solvers.concurrent.MemberEvaluatorFactoryIfc
import ksl.simopt.solvers.concurrent.PooledMemberEvaluatorFactory
import ksl.simopt.solvers.concurrent.SolverFactoryIfc
import ksl.simopt.solvers.concurrent.SolverMemberTask
import ksl.simopt.solvers.concurrent.SolverPortfolio
import ksl.utilities.random.rng.RNStreamProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 *  The answer a solver recommends: the best solution, unless the solver selected a winner by a
 *  further procedure (ISC's clean-up, a concurrent run's confirmation).
 *
 *  The ISC fixture has two minima. The one at x = 8 looks better than it is when evaluated with few
 *  replications, and worse than the one at x = 22 once evaluated with many: its estimate is
 *  `2 - 8/n` against 0 at x = 22. So the lowest point estimate ever recorded (the best solution) is
 *  at x = 8, while the clean-up, which gives each local optimum many replications, selects x = 22.
 */
class RecommendedSolutionTest {

    private fun problem(): ProblemDefinition =
        IscTestSupport.boxProblem(dim = 1, lb = 0.0, ub = 30.0, granularity = 1.0)

    /** A deterministic evaluator whose estimate at x = 8 is optimistic at small replication counts. */
    private class LuckyAtFewReplications(val problemDefinition: ProblemDefinition) : EvaluatorIfc {
        private var calls = 0
        private var designPoints = 0
        private var oracleReps = 0
        override val totalEvaluatorCalls: Int get() = calls
        override val totalDesignPointsEvaluated: Int get() = designPoints
        override val totalOracleReplications: Int get() = oracleReps
        override val totalCachedReplications: Int get() = 0
        override val cache: SolutionCacheIfc? get() = null

        override fun evaluate(evaluationRequest: EvaluationRequest): Map<ModelInputs, Solution> {
            calls++
            val result = LinkedHashMap<ModelInputs, Solution>()
            for (mi in evaluationRequest.modelInputs) {
                designPoints++
                oracleReps += mi.numReplications
                val inputMap = problemDefinition.toInputMap(mi.inputs.toMutableMap())
                val x = inputMap.inputValues[0]
                val count = maxOf(mi.numReplications.toDouble(), 2.0)
                val base = minOf((x - 8.0) * (x - 8.0), (x - 22.0) * (x - 22.0))
                val fx = if (x == 8.0) base + 2.0 - 8.0 / count else base
                val est = EstimatedResponse(problemDefinition.objFnResponseName, fx, 1.0, count)
                result[mi] = Solution(inputMap, est, emptyList(), calls)
            }
            return result
        }
    }

    private fun isc(pd: ProblemDefinition, evaluator: EvaluatorIfc, maxIterations: Int = 1000): ISCSolver {
        val sp = RNStreamProvider()
        val nga = NichingGeneticAlgorithmSolver(
            problemDefinition = pd, evaluator = evaluator, streamNum = 3, streamProvider = sp,
            populationSize = 12, maxIterations = 15, replicationsPerEvaluation = 3
        )
        return ISCSolver(
            problemDefinition = pd,
            evaluator = evaluator,
            streamNum = 1,
            streamProvider = sp,
            replicationsPerEvaluation = 3,
            deltaC = 0.5,
            globalPhase = nga,
            maximumIterations = maxIterations,
            localPhaseFactory = { seed ->
                CompassSolver(
                    problemDefinition = pd, evaluator = evaluator, streamNum = 0, streamProvider = sp,
                    deltaL = 0.5, maxIterations = 25, replicationsPerEvaluation = 3
                ).also { it.seed = seed }
            }
        )
    }

    @Test
    @DisplayName("ISC recommends its clean-up winner and interval, in the solver, its snapshots and its result")
    fun iscRecommendsItsCleanUpWinner() {
        val pd = problem()
        val solver = isc(pd, LuckyAtFewReplications(pd))
        var last: SolverStateSnapshot? = null
        solver.iterationEmitter.attach { last = it }
        solver.runAllIterations()
        assertEquals(8.0, solver.bestSolution.inputMap.inputValues[0],
            "the fixture's lowest point estimate is the optimistic one at x = 8")
        assertEquals(22.0, solver.currentSolution.inputMap.inputValues[0],
            "the fixture's clean-up selects x = 22")
        assertEquals(solver.currentSolution, solver.recommendedSolution)
        assertEquals(solver.confidenceInterval, solver.recommendedSolutionInterval)
        val snapshot = assertNotNull(last).let { last!! }
        assertEquals(solver.currentSolution, snapshot.recommendedSolution,
            "the snapshot after the clean-up iteration carries the winner")
        assertEquals(solver.confidenceInterval, snapshot.recommendedSolutionInterval)
        val result = solver.solverResult as SolverResult.Completed
        assertEquals(solver.currentSolution, result.recommendedSolution)
        assertEquals(solver.confidenceInterval, result.recommendedSolutionInterval)
    }

    @Test
    @DisplayName("ISC stopped before any clean-up recommends its best solution, with no interval")
    fun iscWithoutCleanUpRecommendsItsBestSolution() {
        val pd = problem()
        val solver = isc(pd, LuckyAtFewReplications(pd), maxIterations = 1)
        solver.runAllIterations()
        assertEquals(0, solver.localOptima.size, "one iteration runs only the global phase")
        assertEquals(solver.bestSolution, solver.recommendedSolution)
        assertNull(solver.recommendedSolutionInterval)
    }

    @Test
    @DisplayName("ISC whose clean-up fails recommends its best solution, with no interval")
    fun iscWhoseCleanUpFailsRecommendsItsBestSolution() {
        val pd = problem()
        val lucky = LuckyAtFewReplications(pd)
        lateinit var solver: ISCSolver
        // the clean-up finds no sub-streams left, so it produces no winner
        val failingInCleanUp = object : EvaluatorIfc by lucky {
            override fun evaluate(evaluationRequest: EvaluationRequest): Map<ModelInputs, Solution> {
                if (solver.phase == ISCSolver.Phase.CLEANUP) throw SubStreamsExhaustedException("no sub-streams left")
                return lucky.evaluate(evaluationRequest)
            }
        }
        solver = isc(pd, failingInCleanUp)
        solver.runAllIterations()
        assertEquals(SolverResult.NO_SUB_STREAMS_LEFT, (solver.solverResult as SolverResult.Completed).terminationReason)
        assertNull(solver.recommendedSolutionInterval) { "no clean-up winner, so no interval" }
        assertEquals(solver.bestSolution, solver.recommendedSolution)
    }

    @Test
    @DisplayName("A concurrent ISC member's result carries its clean-up winner")
    fun iscMemberResultCarriesTheWinner() {
        val pd = problem()
        val factory = object : MemberEvaluatorFactoryIfc {
            override fun createEvaluator(memberIndex: Int): EvaluatorIfc = LuckyAtFewReplications(pd)
        }
        val runner = ConcurrentSolverRunner(
            problemDefinition = pd,
            tasks = listOf(SolverMemberTask(SolverFactoryIfc { evaluator, _, _ -> isc(pd, evaluator) }, "isc")),
            evaluatorFactory = factory,
            numWorkers = 1
        )
        runner.launchAll()
        val result = runner.awaitMember(0)
        runner.shutdown()
        assertEquals(8.0, result.bestSolution.inputMap.inputValues[0])
        assertEquals(22.0, result.recommendedSolution.inputMap.inputValues[0],
            "a member is judged by the answer its solver recommends")
    }

    @Test
    @DisplayName("A concurrent restart run with confirmation recommends the confirmed winner, not its best solution")
    fun restartRecommendsTheConfirmedWinner() {
        val pd = problem()
        val solver = RandomRestartSolver(
            problemDefinition = pd,
            evaluator = LuckyAtFewReplications(pd),
            solverFactory = SolverFactoryIfc { evaluator, _, name ->
                StochasticHillClimber(pd, evaluator, maximumIterations = 30, replicationsPerEvaluation = 2, name = name)
            },
            memberEvaluatorFactory = object : MemberEvaluatorFactoryIfc {
                override fun createEvaluator(memberIndex: Int): EvaluatorIfc = LuckyAtFewReplications(pd)
                override fun release(memberIndex: Int, evaluator: EvaluatorIfc, reusable: Boolean) {}
            },
            maxNumRestarts = 6,
            concurrentRestarts = 2,
            concurrentOptions = ConcurrentRunOptions(
                confirmation = ConfirmationOptions(topK = 6, replicationsPerCandidate = 50)
            ),
            streamNum = 1
        )
        // the first restart starts at x = 8, which looks best at 2 replications and worse when confirmed; a restart
        // that finds the basin at x = 22 then wins the confirmation, while the archive keeps x = 8 as the best seen
        solver.startingPoint = pd.toInputMap(mutableMapOf(pd.inputNames.first() to 8.0))
        solver.runAllIterations()
        val winner = assertNotNull(solver.confirmationOutcome).let { solver.confirmationOutcome!!.winner }
        assertNotEquals(winner, solver.bestSolution) { "the fixture must make the winner differ from the best solution" }
        assertEquals(winner, solver.recommendedSolution)
        assertNull(solver.recommendedSolutionInterval)
        assertEquals(winner, (solver.solverResult as SolverResult.Completed).recommendedSolution)
    }

    @Test
    @DisplayName("A portfolio with confirmation recommends the confirmed winner")
    fun portfolioRecommendsTheConfirmedWinner() {
        val pd = makeLKInventoryModelProblemDefinition()
        val shc = SolverFactoryIfc { evaluator, _, name ->
            StochasticHillClimber(pd, evaluator, maximumIterations = 3, replicationsPerEvaluation = 2, name = name)
        }
        val portfolio = SolverPortfolio.create(
            problemDefinition = pd,
            modelBuilder = BuildLKModel,
            members = listOf(SolverMemberTask(shc, "a"), SolverMemberTask(shc, "b")),
            concurrentOptions = ConcurrentRunOptions(
                confirmation = ConfirmationOptions(topK = 2, replicationsPerCandidate = 3)
            ),
            replicationsPerEvaluation = 2,
            streamNum = 1
        )
        portfolio.runAllIterations()
        val winner = assertNotNull(portfolio.confirmationOutcome).let { portfolio.confirmationOutcome!!.winner }
        assertNotEquals(winner, portfolio.bestSolution) { "the fixture must make the winner differ from the best solution" }
        assertEquals(winner, portfolio.recommendedSolution)
        assertEquals(winner, (portfolio.solverResult as SolverResult.Completed).recommendedSolution)
    }

    @Test
    @DisplayName("Every other solver recommends its best solution, with no interval")
    fun otherSolversRecommendTheirBestSolution() {
        val pd = problem()
        val solver = StochasticHillClimber(
            pd, IscTestSupport.FunctionEvaluator(pd, { x -> (x[0] - 15.0) * (x[0] - 15.0) }),
            maximumIterations = 20, replicationsPerEvaluation = 3, streamNum = 1
        )
        solver.runAllIterations()
        assertEquals(solver.bestSolution, solver.recommendedSolution)
        assertNull(solver.recommendedSolutionInterval)
        val result = solver.solverResult as SolverResult.Completed
        assertEquals(solver.bestSolution, result.recommendedSolution)
        assertNull(result.recommendedSolutionInterval)
    }

    @Test
    @DisplayName("A member or restart that fails leaves the current solution as it was")
    fun aFailedMemberLeavesTheCurrentSolution() {
        val pd = problem()
        val lastFails = SolverFactoryIfc { evaluator, index, name ->
            check(index != 1) { "this one fails" }
            StochasticHillClimber(pd, evaluator, maximumIterations = 3, replicationsPerEvaluation = 2, name = name)
        }
        val evaluators = object : MemberEvaluatorFactoryIfc {
            override fun createEvaluator(memberIndex: Int): EvaluatorIfc = LuckyAtFewReplications(pd)
            override fun release(memberIndex: Int, evaluator: EvaluatorIfc, reusable: Boolean) {}
        }
        val restart = RandomRestartSolver(
            problemDefinition = pd, evaluator = LuckyAtFewReplications(pd), solverFactory = lastFails,
            memberEvaluatorFactory = evaluators, maxNumRestarts = 2, concurrentRestarts = 2, streamNum = 1
        )
        val portfolio = SolverPortfolio(
            pd, LuckyAtFewReplications(pd), members = listOf(SolverMemberTask(lastFails, "a"), SolverMemberTask(lastFails, "b")),
            memberEvaluatorFactory = evaluators, streamNum = 1
        )
        for (solver in listOf(restart, portfolio)) {
            solver.runAllIterations()
            assertEquals(true, solver.currentSolution.isValid, solver.name)
        }
    }
}

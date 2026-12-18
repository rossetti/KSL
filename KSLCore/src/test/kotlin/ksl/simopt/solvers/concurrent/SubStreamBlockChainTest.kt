package ksl.simopt.solvers.concurrent

import ksl.simopt.benchmark.FunctionMemberEvaluatorFactory
import ksl.simopt.evaluator.Evaluator
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.ResponseFunctionBuilderIfc
import ksl.simopt.evaluator.ResponseFunctionIfc
import ksl.simopt.evaluator.ResponseFunctionOracle
import ksl.simopt.evaluator.StreamTapePolicy
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.SolverResult
import ksl.simopt.solvers.SolverStatus
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.utilities.random.rng.RNStreamProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/**
 * Concurrent members on chained sub-stream blocks: a member that runs past its first block moves
 * on to blocks of its own, and a member that runs out of sub-streams stops with what it found
 * rather than failing.
 */
class SubStreamBlockChainTest {

    private companion object {
        const val OBJ = "obj"
        const val REPS = 5
    }

    private fun sphere(): ProblemDefinition {
        val pd = ProblemDefinition(
            problemName = "sphere",
            modelIdentifier = "sphere",
            objFnResponseName = OBJ,
            inputNames = listOf("x1", "x2")
        )
        pd.inputVariable("x1", -10.0, 10.0, 0.0)
        pd.inputVariable("x2", -10.0, 10.0, 0.0)
        return pd
    }

    private val responseFunction = ResponseFunctionBuilderIfc { streamProvider ->
        val stream = streamProvider.rnStream(1)
        ResponseFunctionIfc { inputs ->
            val x1 = inputs.getValue("x1")
            val x2 = inputs.getValue("x2")
            mapOf(OBJ to x1 * x1 + x2 * x2 + 0.1 * stream.randU01())
        }
    }

    private fun shc(pd: ProblemDefinition, evaluator: EvaluatorIfc, iterations: Int, name: String? = null) =
        StochasticHillClimber(pd, evaluator, maximumIterations = iterations, replicationsPerEvaluation = REPS, streamNum = 1, name = name)

    private fun shcFactory(pd: ProblemDefinition, iterations: Int) =
        SolverFactoryIfc { evaluator, _, name -> shc(pd, evaluator, iterations, name) }

    private fun tasks(pd: ProblemDefinition, count: Int, iterations: Int): List<SolverMemberTask> {
        val stream = RNStreamProvider().rnStream(2)
        return (0 until count).map { k ->
            SolverMemberTask(solverFactory = shcFactory(pd, iterations), label = "member_$k", startingPoint = pd.startingPoint(stream))
        }
    }

    private fun runAll(
        pd: ProblemDefinition,
        factory: MemberEvaluatorFactoryIfc,
        count: Int,
        iterations: Int
    ): List<SolverMemberResult> {
        val runner = ConcurrentSolverRunner(pd, tasks(pd, count, iterations), factory, numWorkers = 1)
        runner.launchAll()
        val results = runner.awaitAllMembers()
        runner.shutdown()
        return results
    }

    /** An oracle whose tape holds [blockSize] sub-streams and no more. */
    private fun tightOracle(pd: ProblemDefinition, blockSize: Long) = ResponseFunctionOracle(
        modelIdentifier = pd.modelIdentifier,
        responseNames = setOf(OBJ),
        responseFunctionBuilder = responseFunction,
        streamTapePolicy = StreamTapePolicy(initialPosition = 0, blockSize = blockSize, blockLimit = 1)
    )

    private fun reasonOf(result: SolverMemberResult): String =
        (result.solverResult as SolverResult.Completed).terminationReason

    @Test
    @DisplayName("A solver whose tape runs out stops with the best it found, without an exception")
    fun aSolverThatRunsOutStopsCleanly() {
        val pd = sphere()
        // a block of 23 sub-streams holds four evaluations of 5 replications
        val oracle = ResponseFunctionOracle(
            modelIdentifier = pd.modelIdentifier,
            responseNames = setOf(OBJ),
            responseFunctionBuilder = responseFunction,
            streamTapePolicy = StreamTapePolicy(initialPosition = 0, blockSize = 23, blockLimit = 1)
        )
        val evaluator = Evaluator(pd, oracle)
        val solver = shc(pd, evaluator, iterations = 50)
        solver.runAllIterations()
        assertTrue(solver.ranOutOfSubStreams)
        // the refused request is not counted: four evaluations of 5 ran
        assertEquals(20, solver.numReplicationsRequested)
        assertEquals(4, solver.numOracleCalls)
        assertEquals(20, evaluator.totalOracleReplications)
        assertEquals(4, evaluator.totalEvaluatorCalls)
        val result = solver.solverResult as SolverResult.Completed
        assertEquals(SolverResult.NO_SUB_STREAMS_LEFT, result.terminationReason)
        assertTrue(solver.iterationCounter < 50) { "stopped after ${solver.iterationCounter} iterations" }
        assertTrue(solver.bestSolution.penalizedObjFncValue.isFinite())
    }

    @Test
    @DisplayName("A random restart stops when a restart runs out of sub-streams")
    fun aCompositeSolverStopsWhenItsInnerSolverRunsOut() {
        val pd = sphere()
        val oracle = ResponseFunctionOracle(
            modelIdentifier = pd.modelIdentifier,
            responseNames = setOf(OBJ),
            responseFunctionBuilder = responseFunction,
            streamTapePolicy = StreamTapePolicy(initialPosition = 0, blockSize = 23, blockLimit = 1)
        )
        val inner = shc(pd, Evaluator(pd, oracle), iterations = 50)
        val restarts = RandomRestartSolver(inner, maxNumRestarts = 10)
        restarts.runAllIterations()
        assertTrue(restarts.ranOutOfSubStreams)
        assertTrue(inner.ranOutOfSubStreams)
        assertEquals(1, restarts.iterationCounter)
        // the restart's best is kept
        assertTrue(restarts.bestSolution.penalizedObjFncValue <= inner.bestSolution.penalizedObjFncValue)
    }

    @Test
    @DisplayName("A solver that runs out while initializing takes no iteration and still announces its start")
    fun aSolverThatRunsOutWhileInitializingTakesNoIteration() {
        val pd = sphere()
        // a run of 5 replications cannot be placed in a block of 3
        val solver = shc(pd, Evaluator(pd, tightOracle(pd, 3)), iterations = 50)
        val statuses = mutableListOf<SolverStatus>()
        solver.lifeCycleEmitter.attach { statuses.add(it) }
        solver.runAllIterations()
        assertTrue(solver.ranOutOfSubStreams)
        assertEquals(0, solver.iterationCounter)
        assertEquals(0, solver.numReplicationsRequested)
        assertEquals(listOf(SolverStatus.INITIALIZED, SolverStatus.STARTED, SolverStatus.COMPLETED), statuses)
    }

    @Test
    @DisplayName("A starting-point search that runs out passes its best to the solver it served")
    fun aStartingPointSearchThatRunsOutKeepsItsBest() {
        val pd = sphere()
        val solver = shc(pd, Evaluator(pd, tightOracle(pd, 23)), iterations = 50)
        solver.useRandomlyBestStartingPoint(maxRandomStartingPoints = 50, replicationsPerRandomStartingPoint = REPS)
        solver.runAllIterations()
        assertTrue(solver.ranOutOfSubStreams)
        assertEquals(0, solver.iterationCounter)
        assertTrue(solver.bestSolution.penalizedObjFncValue.isFinite()) { solver.bestSolution.asString() }
    }

    @Test
    @DisplayName("A member that runs out of sub-streams completes with its best solution so far")
    fun aMemberThatRunsOutCompletes() {
        val pd = sphere()
        val inner = FunctionMemberEvaluatorFactory(pd, responseFunction, substreamBlockSize = 23)
        // a factory that is never told the member count gives each member a single block
        val unreserved = object : MemberEvaluatorFactoryIfc by inner {
            override fun reserveBlocks(memberCount: Int) {}
        }
        val results = runAll(pd, unreserved, count = 2, iterations = 50)
        for (result in results) {
            assertEquals(MemberStatus.COMPLETED, result.status)
            assertEquals(SolverResult.NO_SUB_STREAMS_LEFT, reasonOf(result))
            assertTrue(result.bestSolution.penalizedObjFncValue.isFinite())
            val usage = inner.substreamUsage(result.memberIndex)!!
            assertTrue(usage.exhausted)
            assertEquals(1L, usage.blocksUsed)
        }
    }

    @Test
    @DisplayName("A member that runs past its first block continues on blocks of its own")
    fun aMemberPastItsFirstBlockContinues() {
        val pd = sphere()
        val factory = FunctionMemberEvaluatorFactory(pd, responseFunction, substreamBlockSize = 12)
        val results = runAll(pd, factory, count = 2, iterations = 10)
        for (result in results) {
            assertEquals(MemberStatus.COMPLETED, result.status)
            assertEquals(SolverResult.MAXIMUM_ITERATIONS_REACHED, reasonOf(result))
            val usage = factory.substreamUsage(result.memberIndex)!!
            assertFalse(usage.exhausted)
            assertTrue(usage.blocksUsed > 1) { "blocks used: ${usage.blocksUsed}" }
            assertTrue(usage.isOverrun)
        }
    }

    @Test
    @DisplayName("The runner reserves its member count, and a factory then refuses an index beyond it")
    fun theRunnerReservesTheMemberCount() {
        val pd = sphere()
        val factory = FunctionMemberEvaluatorFactory(pd, responseFunction)
        var reserved: Int? = null
        val recording = object : MemberEvaluatorFactoryIfc by factory {
            override fun reserveBlocks(memberCount: Int) {
                reserved = memberCount
                factory.reserveBlocks(memberCount)
            }
        }
        ConcurrentSolverRunner(pd, tasks(pd, 3, 1), recording, numWorkers = 1).shutdown()
        assertEquals(3, reserved)
        factory.createEvaluator(2)
        assertThrows(IllegalArgumentException::class.java) { factory.createEvaluator(3) }
        assertThrows(IllegalArgumentException::class.java) { factory.reserveBlocks(0) }
    }
}

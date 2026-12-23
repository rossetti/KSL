package ksl.simopt.benchmark.io

import ksl.simopt.benchmark.BenchmarkExperiment
import ksl.simopt.benchmark.BenchmarkResultSink
import ksl.simopt.benchmark.BenchmarkSolverFactoryIfc
import ksl.simopt.benchmark.BenchmarkSummaryHeader
import ksl.simopt.benchmark.IterationTracePoint
import ksl.simopt.benchmark.ProblemBenchmarkResult
import ksl.simopt.solvers.concurrent.MemberStatus
import ksl.simopt.benchmark.BenchmarkSummary
import ksl.simopt.benchmark.FunctionMemberEvaluatorFactory
import ksl.simopt.benchmark.ProblemCase
import ksl.simopt.benchmark.SolverCase
import ksl.simopt.evaluator.EstimatedResponse
import ksl.simopt.evaluator.FeasibilityFirstComparator
import ksl.simopt.evaluator.ResponseFunctionBuilderIfc
import ksl.simopt.evaluator.ResponseFunctionIfc
import ksl.simopt.evaluator.Solution
import ksl.simopt.problem.InequalityType
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.FixedReplicationsPerEvaluation
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.simopt.solvers.algorithms.pso.ParticleSwarmSolver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import kotlin.time.Instant
import java.nio.file.Path

/**
 * Tests for the benchmark results database: round-tripping a small experiment through
 * the schema, the append semantics that let a trace-enabled rerun land in the same
 * database (decision D3), the multiple-comparison feed shape, and performance-profile
 * data computed from captured traces.
 */
@Timeout(120)
class BenchmarkResultsDbTest {

    @TempDir
    lateinit var tempDir: Path

    // Close every database opened by a test so its SQLite file is released and @TempDir can be
    // deleted; on Windows an open connection blocks the temp-dir cleanup (invisible on Unix).
    private val openDatabases = mutableListOf<AutoCloseable>()

    @AfterEach
    fun closeOpenDatabases() {
        openDatabases.forEach { runCatching { it.close() } }
        openDatabases.clear()
    }

    private companion object {
        const val OBJ = "objFn"
        const val TIGHT = "tight"
        const val SLACK = "slack"
        const val BUDGET = 60
        const val WORKERS = 2
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private fun sphereProblem(
        name: String,
        substreamBlockSize: Int = ksl.simopt.solvers.concurrent.ConcurrentRunOptions.DEFAULT_SUBSTREAM_BLOCK_SIZE
    ): ProblemCase {
        val inputNames = listOf("x1", "x2")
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
            evaluatorFactoryProvider = { pd ->
                FunctionMemberEvaluatorFactory(pd, ResponseFunctionBuilderIfc { streamProvider ->
                    val stream = streamProvider.rnStream(1)
                    ResponseFunctionIfc { inputs ->
                        val x1 = inputs.getValue("x1")
                        val x2 = inputs.getValue("x2")
                        mapOf(OBJ to x1 * x1 + x2 * x2 + 0.1 * stream.randU01())
                    }
                }, substreamBlockSize = substreamBlockSize)
            },
            tags = mapOf("family" to "sphere", "noiseLevel" to "LOW")
        )
    }


    // ── Constrained fixture (A1/A2/A3) ────────────────────────────────────────

    /**
     * A problem with TWO response constraints of which exactly ONE binds, which is the shape the
     * aggregate violation cannot describe. `tight` is held near 5.0 against a limit of 1.0, so it
     * is violated by about 4 and is confidently infeasible; `slack` is held near 0.0 against a
     * limit of 100.0, so it is satisfied with room to spare. The noise is small relative to both
     * margins, so neither verdict depends on the draw.
     */
    private fun constrainedProblem(name: String): ProblemCase {
        val inputNames = listOf("x1", "x2")
        return ProblemCase(
            name = name,
            problemDefinitionFactory = {
                val pd = ProblemDefinition(
                    problemName = name,
                    modelIdentifier = name,
                    objFnResponseName = OBJ,
                    inputNames = inputNames,
                    responseNames = listOf(TIGHT, SLACK)
                )
                for (inputName in inputNames) {
                    pd.inputVariable(inputName, -10.0, 10.0, 0.0)
                }
                pd.responseConstraint(TIGHT, rhsValue = 1.0, inequalityType = InequalityType.LESS_THAN)
                pd.responseConstraint(SLACK, rhsValue = 100.0, inequalityType = InequalityType.LESS_THAN)
                pd
            },
            evaluatorFactoryProvider = { pd ->
                FunctionMemberEvaluatorFactory(pd, ResponseFunctionBuilderIfc { streamProvider ->
                    val stream = streamProvider.rnStream(1)
                    ResponseFunctionIfc { inputs ->
                        val x1 = inputs.getValue("x1")
                        val x2 = inputs.getValue("x2")
                        mapOf(
                            OBJ to x1 * x1 + x2 * x2 + 0.1 * stream.randU01(),
                            TIGHT to 5.0 + 0.01 * stream.randU01(),
                            SLACK to 0.0 + 0.01 * stream.randU01()
                        )
                    }
                })
            },
            tags = mapOf("family" to "constrained")
        )
    }

    private fun shcCase(label: String, repsPerEvaluation: Int): SolverCase {
        return SolverCase(
            label = label,
            solverFactory = BenchmarkSolverFactoryIfc { pd, evaluator, _, name ->
                StochasticHillClimber(
                    pd, evaluator,
                    maximumIterations = 1,
                    replicationsPerEvaluation = repsPerEvaluation,
                    name = name
                )
            },
            description = "SHC at $repsPerEvaluation reps/evaluation"
        )
    }

    private fun runExperiment(
        traces: Boolean,
        verification: Int? = null,
        macroReplications: Int = 2,
        range: IntRange = 1..macroReplications,
        name: String = if (traces) "tracedExp" else "plainExp"
    ): BenchmarkSummary {
        return BenchmarkExperiment(
            name = name,
            problems = listOf(sphereProblem("sphereA"), sphereProblem("sphereB")),
            solverCases = listOf(shcCase("shcA", 10), shcCase("shcB", 5)),
            macroReplications = macroReplications,
            macroReplicationRange = range,
            replicationBudgetPerRun = BUDGET,
            captureIterationTraces = traces,
            verificationReplications = verification,
            numWorkers = WORKERS
        ).run()
    }


    // ── Solver-state fixture (B1/B2/B3) ───────────────────────────────────────

    /**
     * A particle swarm on a mildly noisy sphere. PSO is the solver whose state map carries
     * `swarmDiameter`, the measurement that says directly whether the swarm collapsed.
     */
    private fun psoCase(label: String): SolverCase {
        return SolverCase(
            label = label,
            solverFactory = BenchmarkSolverFactoryIfc { pd, evaluator, memberIndex, name ->
                ParticleSwarmSolver(
                    pd, evaluator,
                    streamNum = memberIndex + 1,
                    swarmSize = 8,
                    replicationsPerEvaluation = FixedReplicationsPerEvaluation(5),
                    name = name
                )
            },
            description = "PSO, swarm of 8"
        )
    }

    private fun runPsoExperiment(
        captureState: Boolean,
        name: String = "psoExp"
    ): BenchmarkSummary {
        return BenchmarkExperiment(
            name = name,
            problems = listOf(sphereProblem("psoSphere")),
            solverCases = listOf(psoCase("pso")),
            macroReplications = 1,
            replicationBudgetPerRun = 600,
            captureIterationTraces = true,
            captureSolverState = captureState,
            numWorkers = 1
        ).run()
    }

    // ── Tests ─────────────────────────────────────────────────────────────────

    // ── NaN values, write failures, legacy schemas, versions (R1.7.1) ─────────

    @Test
    @DisplayName("A NaN solver-state value is stored as null and the rest of its batch survives")
    fun nanSolverStateIsStoredAsNull() {
        val db = BenchmarkResultsDb("nanState.db", tempDir).also { openDatabases += it }
        val summary = runPsoExperiment(captureState = true, name = "nanStateExp")
        // An emptied swarm reports its diameter as NaN. One such value used to fail the whole batch,
        // leaving the table empty beside solverStateCaptured = true.
        val withNaN = summary.traces.mapValues { (_, points) ->
            points.mapIndexed { i, p ->
                if (i == 0) p.copy(solverState = p.solverState + ("swarmDiameter" to Double.NaN)) else p
            }
        }
        val expId = db.saveSummary(summary.copy(traces = withNaN))
        val expected = withNaN.values.sumOf { points -> points.sumOf { it.solverState.size } }
        val states = db.traceStates(expId)
        assertEquals(expected, states.size) { "every state value, NaN included, must have a row" }
        assertTrue(states.any { it.stateName == "swarmDiameter" && it.stateValue == null })
        assertTrue(states.count { it.stateValue != null } > 0)
    }

    @Test
    @DisplayName("One replication per evaluation stores its responses with a null variance")
    fun singleReplicationResponsesAreStored() {
        val db = BenchmarkResultsDb("singleRep.db", tempDir).also { openDatabases += it }
        val summary = BenchmarkExperiment(
            name = "singleRepExp",
            problems = listOf(sphereProblem("sphereSingle")),
            solverCases = listOf(shcCase("shc1", 1)),
            macroReplications = 1,
            replicationBudgetPerRun = BUDGET,
            numWorkers = 1
        ).run()
        val expId = db.saveSummary(summary)
        val expected = summary.allRuns.sumOf { it.responseEstimates.size }
        val rows = db.runResponses(expId)
        assertEquals(expected, rows.size) { "a count-1 estimate's NaN variance lost the whole batch" }
        assertTrue(rows.filter { it.count == 1.0 }.all { it.variance == null })
    }

    @Test
    @DisplayName("A failed batch insert stops the write instead of being logged and lost")
    fun aFailedInsertThrows() {
        val db = BenchmarkResultsDb("failing.db", tempDir).also { openDatabases += it }
        // A column the writer does not know about, NOT NULL and without a default, makes every
        // insert into the table fail inside the shared insert routine.
        db.executeCommand("DROP TABLE tblRunConstraint")
        db.executeCommand(
            "CREATE TABLE tblRunConstraint (runId INTEGER, responseName TEXT, estimate REAL, " +
                "violation REAL, ciUpperLimit REAL, feasibleAtCI INTEGER, extra INTEGER NOT NULL)"
        )
        val e = assertThrows(IllegalStateException::class.java) { db.saveSummary(runConstrainedExperiment("failingExp")) }
        assertTrue(e.message!!.contains("tblRunConstraint")) { e.message }
    }

    @Test
    @DisplayName("A problem whose write fails part way leaves none of its rows, so a resumed run redoes it")
    fun aFailedProblemLeavesNoRows() {
        val db = BenchmarkResultsDb("partial.db", tempDir).also { openDatabases += it }
        // tblRunConstraint is written after the problem, its constraints and its runs, so a failure
        // there would leave those rows behind if each table committed on its own
        db.executeCommand("DROP TABLE tblRunConstraint")
        db.executeCommand(
            "CREATE TABLE tblRunConstraint (runId INTEGER, responseName TEXT, estimate REAL, " +
                "violation REAL, ciUpperLimit REAL, feasibleAtCI INTEGER, extra INTEGER NOT NULL)"
        )
        assertThrows(IllegalStateException::class.java) { db.saveSummary(runConstrainedExperiment("partialExp")) }
        assertTrue(db.problems().isEmpty()) { "problem rows survived: ${db.problems().map { it.problemName }}" }
        assertTrue(db.runs().isEmpty()) { "${db.runs().size} run rows survived" }
        assertTrue(db.completedProblems("partialExp").isEmpty())
    }

    @Test
    @DisplayName("Inserts on a connection holding the write lock check the table on that connection, not another")
    fun insertsInsideAnExclusiveTransaction() {
        val db = BenchmarkResultsDb("locked.db", tempDir).also { openDatabases += it }
        db.getConnection().use { con ->
            // A large problem's transaction spills its pages and takes SQLite's exclusive lock; hold
            // that lock directly. A table check made on any other connection then waits and fails.
            con.createStatement().use { it.execute("BEGIN EXCLUSIVE") }
            val rows = listOf(SolverCaseTableData(1, "a", "first"), SolverCaseTableData(1, "b", "second"))
            assertEquals(2, db.insertAllDbDataIntoTable(con, rows, "tblSolverCase"))
            assertEquals(1, db.insertDbDataIntoTable(con, SolverCaseTableData(1, "c", "third")))
            con.createStatement().use { it.execute("COMMIT") }
        }
        assertEquals(3, db.solverCases().size)
    }

    @Test
    @DisplayName("A database with R1.7's NOT NULL columns is readable but refuses writes")
    fun anR17SchemaIsRefusedForWriting() {
        val db = BenchmarkResultsDb("legacy.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runExperiment(traces = false, name = "beforeLegacy"))
        db.executeCommand("DROP TABLE tblIterationTraceState")
        db.executeCommand(
            "CREATE TABLE tblIterationTraceState (runId INTEGER NOT NULL, iteration INTEGER NOT NULL, " +
                "stateName TEXT NOT NULL, stateValue REAL NOT NULL, PRIMARY KEY (runId, iteration, stateName))"
        )
        val reopened = BenchmarkResultsDb("legacy.db", tempDir).also { openDatabases += it }
        assertTrue(reopened.runs(expId).isNotEmpty()) { "an R1.7 database must stay readable" }
        val e = assertThrows(IllegalStateException::class.java) {
            reopened.saveSummary(runExperiment(traces = false, name = "afterLegacy"))
        }
        assertTrue(e.message!!.contains("created by KSL R1.7")) { e.message }
    }

    @Test
    @DisplayName("A cell that runs past its first sub-stream block is recorded as an overrun, not exhausted")
    fun substreamOverrunIsRecorded() {
        val db = BenchmarkResultsDb("overrun.db", tempDir).also { openDatabases += it }
        fun run(name: String, blockSize: Int) = BenchmarkExperiment(
            name = name,
            problems = listOf(sphereProblem("sphere_$name", substreamBlockSize = blockSize)),
            solverCases = listOf(shcCase("shcO", 5)),
            macroReplications = 1,
            replicationBudgetPerRun = BUDGET,
            numWorkers = 1
        ).run()
        // A budget of 60 replications cannot fit a block of 10 sub-streams; each run of 5 fits a
        // block, so the cell continues on blocks of its own.
        val small = db.saveSummary(run("smallBlock", 10))
        val smallRuns = db.runs(small)
        assertTrue(smallRuns.all {
            it.substreamOverrun == true && (it.substreamsConsumed ?: 0L) > 10L && it.substreamsExhausted == false
        }) {
            smallRuns.map { Triple(it.substreamsConsumed, it.substreamOverrun, it.substreamsExhausted) }.toString()
        }
        assertTrue(smallRuns.all { it.status == MemberStatus.COMPLETED.name })
        val normal = db.saveSummary(run("defaultBlock", ksl.simopt.solvers.concurrent.ConcurrentRunOptions.DEFAULT_SUBSTREAM_BLOCK_SIZE))
        assertTrue(db.runs(normal).all { it.substreamOverrun == false && it.substreamsConsumed != null })
    }

    @Test
    @DisplayName("A cell that runs out of sub-streams completes and is recorded as exhausted")
    fun substreamExhaustionIsRecorded() {
        val db = BenchmarkResultsDb("exhausted.db", tempDir).also { openDatabases += it }
        // a run of 5 replications cannot be placed in a block of 3
        val summary = BenchmarkExperiment(
            name = "exhaustedExp",
            problems = listOf(sphereProblem("sphereX", substreamBlockSize = 3)),
            solverCases = listOf(shcCase("shcX", 5)),
            macroReplications = 1,
            replicationBudgetPerRun = BUDGET,
            numWorkers = 1
        ).run()
        val run = summary.problemResults.single().runs.single()
        assertEquals(MemberStatus.COMPLETED, run.status)
        assertEquals(true, run.substreamsExhausted)
        val saved = db.runs(db.saveSummary(summary)).single()
        assertEquals(true, saved.substreamsExhausted)
    }

    @Test
    @DisplayName("A verification run larger than a sub-stream block is skipped and the experiment completes")
    fun aVerificationThatCannotBePlacedIsSkipped() {
        val summary = BenchmarkExperiment(
            name = "verifySkippedExp",
            problems = listOf(sphereProblem("sphereVS", substreamBlockSize = 10)),
            solverCases = listOf(shcCase("shcVS", 5)),
            macroReplications = 1,
            replicationBudgetPerRun = BUDGET,
            numWorkers = 1,
            verificationReplications = 20
        ).run()
        val problem = summary.problemResults.single()
        assertEquals(MemberStatus.COMPLETED, problem.runs.single().status)
        assertEquals(null, problem.verification)
    }

    @Test
    @DisplayName("A read-only database without the exhaustion column is readable and refuses writes clearly")
    fun aReadOnlyEarlierDatabaseIsReadable() {
        val db = BenchmarkResultsDb("readOnly.db", tempDir)
        val first = db.saveSummary(runExperiment(traces = false, name = "readOnlyExp"))
        db.executeCommand("ALTER TABLE tblRun DROP COLUMN substreamsExhausted")
        db.close()
        val file = tempDir.resolve("readOnly.db").toFile()
        assertTrue(file.setWritable(false))
        try {
            val reopened = BenchmarkResultsDb("readOnly.db", tempDir).also { openDatabases += it }
            assertTrue(reopened.runs(first).isNotEmpty() && reopened.runs(first).all { it.substreamsExhausted == null })
            val e = assertThrows(IllegalStateException::class.java) {
                reopened.saveSummary(runExperiment(traces = false, name = "readOnlyExp2"))
            }
            assertTrue(e.message!!.contains("tblRun.substreamsExhausted")) { e.message }
        } finally {
            file.setWritable(true)
        }
    }

    @Test
    @DisplayName("A database written before the exhaustion column gains it and stays writable")
    fun theExhaustionColumnIsAddedToAnEarlierDatabase() {
        val db = BenchmarkResultsDb("beforeExhaustion.db", tempDir).also { openDatabases += it }
        val first = db.saveSummary(runExperiment(traces = false, name = "beforeExhaustionExp"))
        db.executeCommand("ALTER TABLE tblRun DROP COLUMN substreamsExhausted")
        val reopened = BenchmarkResultsDb("beforeExhaustion.db", tempDir).also { openDatabases += it }
        assertTrue(reopened.runs(first).all { it.substreamsExhausted == null })
        val second = reopened.saveSummary(runExperiment(traces = false, name = "afterExhaustionExp"))
        assertTrue(reopened.runs(second).all { it.substreamsExhausted == false })
    }

    @Test
    @DisplayName("A database missing R1.7.1's run columns refuses writes")
    fun missingRunColumnsAreRefused() {
        val db = BenchmarkResultsDb("missingColumns.db", tempDir).also { openDatabases += it }
        db.executeCommand("ALTER TABLE tblRun DROP COLUMN substreamOverrun")
        val reopened = BenchmarkResultsDb("missingColumns.db", tempDir).also { openDatabases += it }
        val e = assertThrows(IllegalStateException::class.java) {
            reopened.saveSummary(runExperiment(traces = false, name = "missingColumnsExp"))
        }
        assertTrue(e.message!!.contains("tblRun.substreamOverrun")) { e.message }
    }

    @Test
    @DisplayName("A streamed experiment records its version, and a resume keeps the original")
    fun aResumableRunRecordsItsVersion() {
        val db = BenchmarkResultsDb("version.db", tempDir).also { openDatabases += it }
        val experiment = BenchmarkExperiment(
            name = "versionedExp",
            problems = listOf(sphereProblem("sphereV")),
            solverCases = listOf(shcCase("shcV", 5)),
            macroReplications = 1,
            replicationBudgetPerRun = BUDGET,
            numWorkers = 1,
            resultSink = db
        )
        experiment.kslVersion = "R1.7.1-test"
        experiment.run()
        assertEquals("R1.7.1-test", db.experiments().single().kslVersion)

        val header = BenchmarkSummaryHeader(
            experimentName = "resumedExp", macroReplications = 1, replicationBudgetPerRun = BUDGET,
            confirmationTopK = null, confirmationReplications = null, verificationReplications = null,
            numProblems = 1, solverCaseDescriptions = emptyMap(), startTime = Instant.fromEpochMilliseconds(0),
            tracesCaptured = false, solverStateCaptured = false, kslVersion = "first"
        )
        val first = db.beginExperiment(header, resume = false)
        val resumed = db.beginExperiment(header.copy(kslVersion = "second"), resume = true)
        assertEquals(first, resumed)
        assertEquals("first", db.experiments().single { it.expId == first }.kslVersion)
    }

    @Test
    @DisplayName("A small experiment round-trips: every table row matches the in-memory summary")
    fun roundTripSmallExperiment() {
        val db = BenchmarkResultsDb("bench.db", tempDir).also { openDatabases += it }
        val summary = runExperiment(traces = false, verification = 20)
        val expId = db.saveSummary(summary, kslVersion = "test")
        assertEquals(1, expId)

        val experiment = db.experiments().single()
        assertEquals("plainExp", experiment.expName)
        assertEquals(BUDGET, experiment.replicationBudgetPerRun)
        assertEquals(2, experiment.macroReplications)
        assertEquals(20, experiment.verificationReplications)
        assertTrue(!experiment.tracesCaptured)
        assertEquals("test", experiment.kslVersion)

        val problems = db.problems(expId)
        assertEquals(2, problems.size)
        for (problem in problems) {
            assertEquals(2, problem.dimension)
            assertEquals("MINIMIZE", problem.optimizationType)
            assertEquals("BEST_FOUND", problem.gapType)
            assertNotNull(problem.gapBasisObjective)
            assertNotNull(problem.winnerObjective)
            assertTrue(problem.tagsJson!!.contains("sphere"))
        }

        assertEquals(2, db.solverCases(expId).size)
        assertTrue(db.solverCaseParameters(expId).isNotEmpty())
        assertEquals(
            setOf("shcA", "shcB"),
            db.solverCaseParameters(expId).map { it.solverLabel }.toSet()
        )

        val runs = db.runs(expId)
        assertEquals(summary.allRuns.size, runs.size)
        val sourceByLabel = summary.allRuns.associateBy { it.cellLabel }
        for (row in runs) {
            val source = sourceByLabel.getValue(row.cellLabel)
            assertEquals(source.bestObjective, row.bestObjective)
            assertEquals(source.numReplicationsRequested, row.numReplicationsRequested)
            assertEquals(source.status.name, row.status)
            assertEquals(source.repNum, row.repNum)
            assertEquals(source.gap, row.gap)
            assertTrue(row.bestValid)
            assertTrue(row.startingPointJson.contains("x1"))
        }

        assertTrue(db.confirmations(expId).isNotEmpty())

        // CPU time is the portable cost measure: wall clock depends on the worker count and on
        // what else the machine was doing, so it cannot be compared across runs or machines.
        // It is measured on the member worker only, which is why it is bounded ABOVE by wall
        // clock times the worker count and is not expected to approach it.
        val timed = runs.filter { it.cpuTimeMillis != null }
        assertTrue(timed.isNotEmpty()) {
            "no cell reported CPU time; the JVM supports it here, so this is a wiring failure"
        }
        for (row in timed) {
            assertTrue(row.cpuTimeMillis!! >= 0) { "cell ${row.cellLabel} reported negative CPU time" }
            val wall = row.wallClockMillis
            if (wall != null) {
                assertTrue(row.cpuTimeMillis!! <= (wall + 1) * WORKERS) {
                    "cell ${row.cellLabel} reported ${row.cpuTimeMillis} ms of CPU against " +
                        "$wall ms of wall clock on $WORKERS workers, which is not physically " +
                        "possible — the field is reading the wrong clock"
                }
            }
        }
        // Deliberately NOT asserting a positive value here. These cells run a single hill-climbing
        // iteration and can finish in well under a millisecond of CPU, so a millisecond-resolution
        // field legitimately floors to zero and an "at least one is positive" assertion is a coin
        // flip. That the measurement is live is pinned by `cpuTimeIsActuallyMeasuredOnRealWork`,
        // on a fixture that does enough work for the answer to be unambiguous.

        // One summary row per problem whose confirmation stage ran, carrying the counts that make
        // a degenerate selection visible. These problems are unconstrained, so no selection here
        // can be degenerate; a true flag would mean the condition is being reported spuriously.
        val confirmationSummaries = db.confirmationSummaries(expId)
        assertEquals(setOf("sphereA", "sphereB"), confirmationSummaries.map { it.problemName }.toSet())
        for (row in confirmationSummaries) {
            assertTrue(row.numCandidates > 0)
            assertEquals(row.numCandidates, row.numConfidentlyFeasible) {
                "an unconstrained problem's candidates are all trivially feasible"
            }
            assertTrue(!row.selectionDegenerate)
        }

        val verifications = db.verifications(expId)
        assertEquals(setOf("sphereA", "sphereB"), verifications.map { it.problemName }.toSet())
        assertTrue(verifications.all { it.count == 20.0 })
        assertTrue(db.traces(expId).isEmpty())
    }

    @Test
    @DisplayName("D3: a later trace-enabled rerun appends into the same database under a fresh id")
    fun traceEnabledRerunAppendsIntoSameDatabase() {
        val db = BenchmarkResultsDb("bench.db", tempDir).also { openDatabases += it }
        val exp1 = db.saveSummary(runExperiment(traces = false))
        // reopen the same file (no delete) as a separate session and save a traced rerun
        val reopened = BenchmarkResultsDb("bench.db", tempDir).also { openDatabases += it }
        val exp2 = reopened.saveSummary(runExperiment(traces = true))
        assertEquals(exp1 + 1, exp2)
        assertEquals(2, reopened.experiments().size)

        val traceRows = reopened.traces(exp2)
        assertTrue(traceRows.isNotEmpty())
        assertTrue(reopened.traces(exp1).isEmpty())
        val runIds1 = reopened.runs(exp1).map { it.runId }.toSet()
        val runIds2 = reopened.runs(exp2).map { it.runId }.toSet()
        assertTrue(runIds1.intersect(runIds2).isEmpty())
        assertTrue(traceRows.all { it.runId in runIds2 })
        // every completed run of the traced experiment has a trace ending at its budget consumption
        val runsById = reopened.runs(exp2).associateBy { it.runId }
        for ((runId, points) in traceRows.groupBy { it.runId }) {
            val run = runsById.getValue(runId)
            val lastPoint = points.maxBy { it.iteration }
            assertEquals(run.numReplicationsRequested, lastPoint.cumulativeReplications)
        }
    }

    @Test
    @DisplayName("The MCB feed has one equal-length array per solver case and constructs an analyzer")
    fun mcbFeedShape() {
        val db = BenchmarkResultsDb("mcb.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runExperiment(traces = false))
        val dataMap = db.mcbDataMap(expId, "sphereA")
        assertEquals(setOf("shcA", "shcB"), dataMap.keys)
        assertTrue(dataMap.values.all { it.size == 2 })
        val analyzer = db.mcbAnalyzer(expId, "sphereA")
        assertNotNull(analyzer)
    }

    @Test
    @DisplayName("The MCB feed declines a single-macro-replication experiment instead of throwing")
    fun mcbAnalyzerDeclinesSingleMacroReplication() {
        val db = BenchmarkResultsDb("mcbSingle.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runExperiment(traces = false, macroReplications = 1))
        // The runs are still recorded and readable -- only the comparison is declined.
        val dataMap = db.mcbDataMap(expId, "sphereA")
        assertEquals(setOf("shcA", "shcB"), dataMap.keys)
        assertTrue(dataMap.values.all { it.size == 1 })
        // One observation per case leaves no degrees of freedom for the interval arithmetic.
        assertNull(db.mcbAnalyzer(expId, "sphereA"))
    }

    @Test
    @DisplayName("Performance-profile data comes from captured traces with fractions in range")
    fun performanceProfileFromTraces() {
        val db = BenchmarkResultsDb("prof.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runExperiment(traces = true))
        val profile = db.performanceProfile(expId, tau = 5.0, numPoints = 10)
        assertTrue(profile.isNotEmpty())
        assertEquals(setOf("shcA", "shcB"), profile.map { it.solverLabel }.toSet())
        assertEquals(2 * 10, profile.size)
        for (point in profile) {
            assertTrue(point.budgetFraction > 0.0 && point.budgetFraction <= 1.0)
            assertTrue(point.fractionSolved in 0.0..1.0)
        }
        // the cell that set each problem's gap basis solves by the full budget
        val atFullBudget = profile.filter { it.budgetFraction == 1.0 }
        assertTrue(atFullBudget.any { it.fractionSolved > 0.0 })
        // monotone non-decreasing in the budget fraction per solver
        for ((_, points) in profile.groupBy { it.solverLabel }) {
            val ordered = points.sortedBy { it.budgetFraction }.map { it.fractionSolved }
            assertTrue(ordered.zipWithNext().all { (a, b) -> b >= a })
        }
        // an untraced experiment yields no profile data
        val plainId = db.saveSummary(runExperiment(traces = false))
        assertTrue(db.performanceProfile(plainId, tau = 5.0).isEmpty())
    }

    @Test
    @DisplayName("A study run in blocks pools to the same MCB feed as the same study run whole")
    fun blockedStudyPoolsToTheWholeStudyMcbFeed() {
        val db = BenchmarkResultsDb("mcbPooled.db", tempDir).also { openDatabases += it }
        val whole = db.saveSummary(runExperiment(traces = false, macroReplications = 4, name = "whole"))
        val block1 = db.saveSummary(
            runExperiment(traces = false, macroReplications = 4, range = 1..2, name = "block1")
        )
        val block2 = db.saveSummary(
            runExperiment(traces = false, macroReplications = 4, range = 3..4, name = "block2")
        )

        val wholeFeed = db.mcbDataMap(whole, "sphereA")
        val pooledFeed = db.mcbDataMap(listOf(block1, block2), "sphereA")
        assertEquals(wholeFeed.keys, pooledFeed.keys)
        for ((label, values) in wholeFeed) {
            assertEquals(values.toList(), pooledFeed.getValue(label).toList()) {
                "Pooled feed differs for solver $label"
            }
        }

        // and the analyzer sees all four observations, not two of them twice
        val analyzer = db.mcbAnalyzer(listOf(block1, block2), "sphereA")
        assertNotNull(analyzer)
        assertTrue(pooledFeed.values.all { it.size == 4 }) {
            "Expected four pooled observations per solver, got ${pooledFeed.mapValues { it.value.size }}"
        }
    }

    @Test
    @DisplayName("Pooling the same block twice is rejected rather than silently doubling the sample")
    fun poolingOverlappingBlocksIsRejected() {
        val db = BenchmarkResultsDb("mcbOverlap.db", tempDir).also { openDatabases += it }
        val block1 = db.saveSummary(
            runExperiment(traces = false, macroReplications = 4, range = 1..2, name = "block1")
        )
        val alsoBlock1 = db.saveSummary(
            runExperiment(traces = false, macroReplications = 4, range = 1..2, name = "block1Again")
        )
        assertThrows(IllegalArgumentException::class.java) {
            db.mcbDataMap(listOf(block1, alsoBlock1), "sphereA")
        }
    }

    @Test
    @DisplayName("A blocked study's performance profile matches the whole study's")
    fun blockedStudyPoolsToTheWholeStudyProfile() {
        val db = BenchmarkResultsDb("profilePooled.db", tempDir).also { openDatabases += it }
        val whole = db.saveSummary(runExperiment(traces = true, macroReplications = 4, name = "whole"))
        val block1 = db.saveSummary(
            runExperiment(traces = true, macroReplications = 4, range = 1..2, name = "block1")
        )
        val block2 = db.saveSummary(
            runExperiment(traces = true, macroReplications = 4, range = 3..4, name = "block2")
        )

        // These problems have no reference solution, so each experiment recorded its own
        // best-found basis and the blocks disagree; the pooled profile must recompute the basis
        // across every pooled run rather than use one block's.
        val wholeProfile = db.performanceProfile(whole, tau = 1.0).sortedWith(
            compareBy({ it.solverLabel }, { it.budgetFraction })
        )
        val pooledProfile = db.performanceProfile(listOf(block1, block2), tau = 1.0).sortedWith(
            compareBy({ it.solverLabel }, { it.budgetFraction })
        )
        assertEquals(wholeProfile, pooledProfile)
        assertTrue(wholeProfile.isNotEmpty()) { "The profile fixture produced no points" }
    }

    // ── A1/A2/A3: per-constraint and per-response recording ───────────────────

    private fun runConstrainedExperiment(name: String = "constrainedExp"): BenchmarkSummary {
        return BenchmarkExperiment(
            name = name,
            problems = listOf(constrainedProblem("twoConstraints")),
            solverCases = listOf(shcCase("shcA", 10)),
            macroReplications = 2,
            replicationBudgetPerRun = BUDGET,
            numWorkers = WORKERS
        ).run()
    }

    /**
     * The aggregate `responseConstraintViolation` is a plain SUM of the per-constraint violations,
     * so the decomposition is checkable against the number that was already being recorded rather
     * than against a freshly computed expectation. That is the strongest available statement that
     * the new rows describe the same run: they must add up to the old column, and they must
     * attribute the whole of it to the one constraint that binds.
     */
    @Test
    @DisplayName("Per-constraint rows attribute the aggregate violation to the constraint that binds")
    fun perConstraintRowsDecomposeTheAggregateViolation() {
        val db = BenchmarkResultsDb("constraints.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runConstrainedExperiment())

        val runs = db.runs(expId)
        assertTrue(runs.isNotEmpty())
        val constraintsByRun = db.runConstraints(expId).groupBy { it.runId }
        assertEquals(runs.size, constraintsByRun.size) { "every cell must contribute constraint rows" }

        for (run in runs) {
            val rows = constraintsByRun.getValue(run.runId).associateBy { it.responseName }
            assertEquals(setOf(TIGHT, SLACK), rows.keys)

            assertEquals(run.responseConstraintViolation, rows.values.sumOf { it.violation }, 1e-9) {
                "the per-constraint violations must sum to the aggregate the run row already carried"
            }

            val tight = rows.getValue(TIGHT)
            val slack = rows.getValue(SLACK)
            assertTrue(tight.violation > 0.0) { "the tight constraint should bind, got ${tight.violation}" }
            assertEquals(0.0, slack.violation) { "the slack constraint should not bind" }
            assertTrue(!tight.feasibleAtCI) { "the tight constraint cannot be declared feasible" }
            assertTrue(slack.feasibleAtCI) { "the slack constraint is satisfied with room to spare" }

            // The interval is what makes "not feasible" a statistical claim rather than a point one.
            assertNotNull(tight.ciUpperLimit)
            assertTrue(tight.ciUpperLimit!! > 0.0) { "an infeasible constraint's upper limit exceeds zero" }
            assertTrue(slack.ciUpperLimit!! < 0.0) { "a confidently feasible constraint's upper limit is below zero" }
        }
    }

    /**
     * The constraint definitions travel with the results, so "was this winner feasible?" is a join
     * rather than a lookup in a specification document.
     */
    @Test
    @DisplayName("The problem's constraints are recorded, so the database says what a run had to meet")
    fun problemConstraintsAreSelfDescribing() {
        val db = BenchmarkResultsDb("problemConstraints.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runConstrainedExperiment())

        val defined = db.problemConstraints(expId).associateBy { it.responseName }
        assertEquals(setOf(TIGHT, SLACK), defined.keys)
        assertEquals(1.0, defined.getValue(TIGHT).rhsValue)
        assertEquals(100.0, defined.getValue(SLACK).rhsValue)
        assertTrue(defined.values.all { it.inequalityType == "LESS_THAN" })
        assertTrue(defined.values.all { it.problemName == "twoConstraints" })

        // The join the archive exists to support: every recorded constraint has a matching
        // assessment on every cell, with no orphan on either side.
        val assessed = db.runConstraints(expId).map { it.responseName }.toSet()
        assertEquals(defined.keys, assessed)
    }

    /**
     * A3's reason for existing. `tblRun` preserves the best point's INPUTS, which is enough to
     * re-simulate but not to re-select: ranking needs each response's average, variance and count.
     * This rebuilds solutions from the stored rows alone and asserts they rank identically to the
     * in-memory ones under the rule confirmation actually uses — which is the precondition for
     * replaying a selection offline instead of re-running a 32-hour search.
     */
    @Test
    @DisplayName("Solutions rebuilt from stored responses rank identically to the originals")
    fun storedResponsesAreSufficientToReplaySelection() {
        val db = BenchmarkResultsDb("replay.db", tempDir).also { openDatabases += it }
        val summary = runConstrainedExperiment()
        val expId = db.saveSummary(summary)

        val problemResult = summary.problemResults.single()
        val problemDefinition = problemResult.winner!!.problemDefinition
        val responsesByRun = db.runResponses(expId).groupBy { it.runId }
        val runsByCell = db.runs(expId).associateBy { it.cellLabel }

        val rebuilt = problemResult.runs.map { run ->
            val row = runsByCell.getValue(run.cellLabel)
            val stored = responsesByRun.getValue(row.runId).associateBy { it.responseName }
            fun estimate(name: String): EstimatedResponse {
                val r = stored.getValue(name)
                return EstimatedResponse(name, r.average, r.variance ?: Double.NaN, r.count)
            }
            Solution(
                inputMap = problemDefinition.toInputMap(run.bestInputs.toMutableMap()),
                estimatedObjFnc = estimate(OBJ),
                responseEstimates = listOf(estimate(TIGHT), estimate(SLACK)),
                evaluationNumber = 1
            )
        }

        // Every response the original carried survived the round trip, value for value.
        for ((index, run) in problemResult.runs.withIndex()) {
            for ((name, original) in run.responseEstimates) {
                val restored = (rebuilt[index].responseEstimates + rebuilt[index].estimatedObjFnc)
                    .single { it.name == name }
                assertEquals(original.average, restored.average)
                assertEquals(original.count, restored.count)
            }
        }

        // The ranking check. FeasibilityFirstComparator judges an infeasible candidate by its
        // total response-constraint violation -- which tblRun recorded independently, as a single
        // aggregate column, before any of this phase's tables existed. So ordering the rebuilt
        // solutions with the comparator and ordering the run rows by that column are two routes to
        // the same answer, and they must agree. If the stored per-response estimates were
        // insufficient to reconstruct a rankable solution, they would not.
        val comparator = FeasibilityFirstComparator()
        val byCell = problemResult.runs.map { it.cellLabel }
        val rebuiltOrder = problemResult.runs.indices
            .sortedWith { a, b ->
                val c = comparator.compare(rebuilt[a], rebuilt[b])
                if (c != 0) c else byCell[a].compareTo(byCell[b])
            }
            .map { byCell[it] }
        val expectedOrder = problemResult.runs.indices
            .sortedWith(
                compareBy(
                    { runsByCell.getValue(byCell[it]).responseConstraintViolation },
                    { byCell[it] }
                )
            )
            .map { byCell[it] }
        assertEquals(expectedOrder, rebuiltOrder) {
            "solutions rebuilt from tblRunResponse do not rank as the recorded violations say they should"
        }
        assertTrue(expectedOrder.size > 1) { "a single cell cannot demonstrate an ordering" }

        assertTrue(rebuilt.none { it.isResponseConstraintFeasible() }) {
            "the fixture no longer exercises the infeasible branch"
        }
    }

    // ── B1/B2/B3: solver state on iteration traces ────────────────────────────

    /**
     * The measurement this item exists for. PSO publishes `swarmDiameter` on every iteration and
     * the library was discarding it, so the conclusion that a swarm collapsed prematurely rested on
     * inference — identical results across a ninefold budget increase — rather than on the number
     * the solver had already computed.
     *
     * Note what is asserted about its shape. The swarm CONTRACTS over a converging run, but it does
     * not contract monotonically: measured on this fixture it falls from 0.58 to 0.18 while rising
     * again on 5 of 14 steps. A strict-decrease assertion would fail a correct implementation, so
     * the claim made here is the one that is true and that matters — the diameter is recorded, it
     * stays within its documented range, and it ends the run a fraction of where it started.
     */
    @Test
    @DisplayName("A PSO run records its swarm diameter, and the swarm contracts over the run")
    fun solverStateIsCapturedAndTracksConvergence() {
        val db = BenchmarkResultsDb("solverState.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runPsoExperiment(captureState = true))

        assertTrue(db.experiments().single().solverStateCaptured)

        val states = db.traceStates(expId)
        assertTrue(states.isNotEmpty()) { "state capture was on but no state rows were written" }
        assertTrue(states.any { it.stateName == "swarmDiameter" }) {
            "expected swarmDiameter among ${states.map { it.stateName }.toSet()}"
        }

        // Long format: the key set is whatever the solver chose to publish, and every captured
        // iteration carries the same one.
        val byIteration = states.groupBy { it.iteration }
        val keySets = byIteration.values.map { rows -> rows.map { it.stateName }.toSet() }.toSet()
        assertEquals(1, keySets.size) { "the state key set varied across iterations: $keySets" }

        val diameters = states.filter { it.stateName == "swarmDiameter" }
            .sortedBy { it.iteration }
            .mapNotNull { it.stateValue }
        assertTrue(diameters.size >= 5) { "too few iterations to say anything about contraction" }
        assertTrue(diameters.all { it in 0.0..1.0 }) {
            "the normalized diameter left its documented range: $diameters"
        }
        assertTrue(diameters.last() < diameters.first() / 2.0) {
            "the swarm did not contract: first=${diameters.first()} last=${diameters.last()}"
        }
    }

    /**
     * That CPU time is really measured rather than defaulted, on a fixture that does enough work
     * for a millisecond-resolution answer to be unambiguous. A particle swarm over several hundred
     * evaluations cannot finish in under a millisecond of CPU, so a zero here means the measurement
     * is not running — which is the failure a round-trip test on single-iteration cells cannot
     * distinguish from a cell that was simply too quick to measure.
     */
    @Test
    @DisplayName("CPU time is actually measured on a cell that does real work")
    fun cpuTimeIsActuallyMeasuredOnRealWork() {
        val db = BenchmarkResultsDb("cpuTime.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runPsoExperiment(captureState = false, name = "cpuExp"))
        val runs = db.runs(expId)
        assertTrue(runs.isNotEmpty())
        for (row in runs) {
            assertNotNull(row.cpuTimeMillis) {
                "cell ${row.cellLabel} reported no CPU time at all; the JVM supports it here"
            }
            assertTrue(row.cpuTimeMillis!! > 0) {
                "cell ${row.cellLabel} reported zero CPU time for a full swarm search, so the " +
                    "measurement is not running"
            }
        }
    }

    /**
     * The flag has to mean something on its own, or it is not a flag. Traces without state capture
     * must produce trace rows and no state rows — and the experiment row must say so, so that an
     * empty state table is never ambiguous between "not asked for" and "the solvers had nothing
     * to say".
     */
    @Test
    @DisplayName("Trace capture without state capture records traces and no solver state")
    fun traceCaptureAloneWritesNoSolverState() {
        val db = BenchmarkResultsDb("tracesOnly.db", tempDir).also { openDatabases += it }
        val expId = db.saveSummary(runPsoExperiment(captureState = false, name = "tracesOnlyExp"))

        assertTrue(db.traces(expId).isNotEmpty()) { "the fixture captured no traces at all" }
        assertTrue(db.traceStates(expId).isEmpty())
        assertTrue(!db.experiments().single().solverStateCaptured)
    }

    /**
     * Solver state rides on trace points, so asking for it without traces would record nothing and
     * give no reason why. That is the silent no-op this whole effort is about removing, so the
     * combination is refused at construction instead.
     */
    @Test
    @DisplayName("Asking for solver state without traces is refused rather than silently ignored")
    fun solverStateWithoutTraceCaptureIsRefused() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            BenchmarkExperiment(
                name = "badExp",
                problems = listOf(sphereProblem("sphereA")),
                solverCases = listOf(shcCase("shcA", 10)),
                macroReplications = 1,
                replicationBudgetPerRun = BUDGET,
                captureIterationTraces = false,
                captureSolverState = true
            )
        }
        assertTrue(error.message!!.contains("captureIterationTraces")) {
            "the message must name the flag that is missing, got: ${error.message}"
        }
    }

    // ── D1–D4: incremental persistence and problem-level resume ───────────────

    /** Simulates a crash: delegates to the real sink but dies partway through a nominated problem. */
    private class CrashingSink(
        private val delegate: BenchmarkResultSink,
        private val failOnProblemNumber: Int
    ) : BenchmarkResultSink {
        var problemsSeen = 0
            private set

        override fun beginExperiment(header: BenchmarkSummaryHeader, resume: Boolean): Int =
            delegate.beginExperiment(header, resume)

        override fun problemCompleted(
            expId: Int,
            result: ProblemBenchmarkResult,
            traces: Map<String, List<IterationTracePoint>>
        ) {
            problemsSeen++
            if (problemsSeen == failOnProblemNumber) {
                throw IllegalStateException("simulated interruption during problem ${result.problemName}")
            }
            delegate.problemCompleted(expId, result, traces)
        }

        override fun endExperiment(
            expId: Int,
            endTime: Instant,
            solverConfigurations: Map<String, Map<String, String>>
        ) = delegate.endExperiment(expId, endTime, solverConfigurations)

        override fun completedProblems(expName: String): Set<String> = delegate.completedProblems(expName)
    }

    private fun threeProblemExperiment(
        sink: BenchmarkResultSink?,
        name: String = "resumable"
    ): BenchmarkExperiment {
        return BenchmarkExperiment(
            name = name,
            problems = listOf(sphereProblem("p1"), sphereProblem("p2"), sphereProblem("p3")),
            solverCases = listOf(shcCase("shcA", 10)),
            macroReplications = 2,
            replicationBudgetPerRun = BUDGET,
            resultSink = sink,
            numWorkers = WORKERS
        )
    }

    /**
     * The claim the whole sink exists to support, and the one worth watching fail: an experiment
     * killed after its second problem, re-run, must skip the two already recorded and produce
     * results identical to one that was never interrupted.
     *
     * The failure this guards is subtle. A resume that silently RE-RAN the finished problems would
     * still end with three problems in the database and still look right; so would one that skipped
     * them but addressed its starting points by position within the pass rather than within the
     * study, quietly giving problem 3 the streams meant for problem 1. Both are checked here: the
     * skipped problems must not be re-recorded, and the resumed problem's cells must match an
     * uninterrupted run's cell for cell.
     */
    @Test
    @DisplayName("An interrupted experiment resumes, skipping recorded problems and matching an uninterrupted run")
    fun interruptedExperimentResumesWithoutRepeatingOrDrifting() {
        val db = BenchmarkResultsDb("resume.db", tempDir).also { openDatabases += it }

        // 1. Die during problem 3, so problems 1 and 2 are recorded and the record is never closed.
        val crashing = CrashingSink(db, failOnProblemNumber = 3)
        assertThrows(IllegalStateException::class.java) {
            threeProblemExperiment(crashing).run()
        }
        val interruptedExpId = db.experiments().single().expId
        assertEquals(setOf("p1", "p2"), db.problems(interruptedExpId).map { it.problemName }.toSet())
        assertEquals("", db.experiments().single().endTime) {
            "an interrupted experiment must be left unfinished; that is what makes it resumable"
        }
        val rowsBeforeResume = db.runs(interruptedExpId).associateBy { it.cellLabel }

        // 2. Re-run. The sink reports what is already there and the experiment skips it.
        val resumedSummary = threeProblemExperiment(db).run()
        assertEquals(listOf("p3"), resumedSummary.problemResults.map { it.problemName }) {
            "the resumed run must execute only the outstanding problem"
        }

        // 3. One experiment record, now closed, holding all three problems exactly once.
        val experiment = db.experiments().single()
        assertEquals(interruptedExpId, experiment.expId) {
            "the resumed run must attach to the interrupted record rather than open a new one"
        }
        assertTrue(experiment.endTime.isNotEmpty()) { "the resumed run must close the record" }
        assertEquals(3, experiment.numProblems) {
            "numProblems describes the study, not the pass that happened to finish it"
        }
        assertEquals(setOf("p1", "p2", "p3"), db.problems(interruptedExpId).map { it.problemName }.toSet())

        val allRuns = db.runs(interruptedExpId)
        assertEquals(allRuns.size, allRuns.map { it.cellLabel }.toSet().size) {
            "a cell was recorded twice: the resume re-ran work it should have skipped"
        }

        // The rows written before the interruption are untouched, byte for byte.
        for ((cellLabel, before) in rowsBeforeResume) {
            val after = allRuns.single { it.cellLabel == cellLabel }
            assertEquals(before.bestObjective, after.bestObjective)
            assertEquals(before.runId, after.runId)
        }

        // 4. The outstanding problem must match a run that was never interrupted. Starting points
        //    are addressed by (problem, macro-replication) within the STUDY, so skipping problems
        //    must not shift them.
        val reference = BenchmarkResultsDb("reference.db", tempDir).also { openDatabases += it }
        val referenceExpId = reference.saveSummary(threeProblemExperiment(null, name = "reference").run())
        val referenceP3 = reference.runs(referenceExpId)
            .filter { it.problemName == "p3" }
            .associateBy { it.cellLabel }
        val resumedP3 = allRuns.filter { it.problemName == "p3" }.associateBy { it.cellLabel }

        assertEquals(referenceP3.keys, resumedP3.keys)
        assertTrue(referenceP3.isNotEmpty()) { "the comparison fixture produced no cells" }
        for ((cellLabel, expected) in referenceP3) {
            val actual = resumedP3.getValue(cellLabel)
            assertEquals(expected.bestObjective, actual.bestObjective) {
                "resumed cell $cellLabel drifted from the uninterrupted run"
            }
            assertEquals(expected.startingPointJson, actual.startingPointJson) {
                "resumed cell $cellLabel started somewhere else: the starting point is being " +
                    "addressed by position within the pass rather than within the study"
            }
        }
    }

    /**
     * Resume must be the exception, not the rule. A COMPLETED experiment re-run under the same name
     * appends alongside as it always has — the append semantics the database documents — and skips
     * nothing. Only an unfinished record is resumed into.
     */
    @Test
    @DisplayName("Re-running a completed experiment appends under a fresh id and skips nothing")
    fun completedExperimentIsNeverResumedInto() {
        val db = BenchmarkResultsDb("noResume.db", tempDir).also { openDatabases += it }

        val first = threeProblemExperiment(db, name = "finished").run()
        assertEquals(3, first.problemResults.size)
        assertTrue(db.completedProblems("finished").isEmpty()) {
            "a finished experiment must report nothing as resumable"
        }

        val second = threeProblemExperiment(db, name = "finished").run()
        assertEquals(3, second.problemResults.size) { "nothing should have been skipped" }
        assertEquals(2, db.experiments().size)
        assertEquals(listOf(1, 2), db.experiments().map { it.expId }.sorted())
    }

    /**
     * Without a sink nothing changes: no skipping is possible, because the only thing that can ever
     * cause a skip is a sink reporting a problem as already recorded.
     */
    @Test
    @DisplayName("With no sink every problem runs, whatever the database already holds")
    fun noSinkMeansNoSkipping() {
        val db = BenchmarkResultsDb("sinkless.db", tempDir).also { openDatabases += it }
        db.saveSummary(threeProblemExperiment(null, name = "sinkless").run())
        val second = threeProblemExperiment(null, name = "sinkless").run()
        assertEquals(listOf("p1", "p2", "p3"), second.problemResults.map { it.problemName })
    }
}

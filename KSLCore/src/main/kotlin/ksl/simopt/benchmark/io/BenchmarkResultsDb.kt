package ksl.simopt.benchmark.io

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Instant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import ksl.simopt.benchmark.BenchmarkResultSink
import ksl.simopt.benchmark.BenchmarkSummary
import ksl.simopt.benchmark.BenchmarkSummaryHeader
import ksl.simopt.benchmark.IterationTracePoint
import ksl.simopt.benchmark.ProblemBenchmarkResult
import ksl.utilities.io.KSL
import ksl.utilities.io.dbutil.ResultSetRowIterator
import ksl.utilities.io.dbutil.SQLiteDb
import ksl.utilities.statistic.MultipleComparisonAnalyzer
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException

/**
 *  One point of performance-profile data: the fraction of a solver case's (problem,
 *  macro-replication) cells that reached the solve threshold within the given fraction
 *  of the replication budget.
 */
data class PerformanceProfilePoint(
    val solverLabel: String,
    val budgetFraction: Double,
    val fractionSolved: Double
)

/**
 *  The results database for benchmark experiments: SQLite by default (via the SQLiteDb
 *  base), holding the tables described by the table-data classes of this package.
 *
 *  Append semantics: by default the database is NOT deleted if it exists, and only
 *  missing tables are created — so successive experiments (including a later
 *  trace-enabled rerun of a problem) accumulate in one file under fresh experiment and
 *  run ids. Set deleteIfExists true to start clean.
 *
 *  Capture is post-run and bulk: run the `ksl.simopt.benchmark.BenchmarkExperiment`,
 *  then hand its summary to [saveSummary]. The returned experiment id keys every table.
 *
 *  Post-processing helpers pull typed rows back out (one function per table), feed a
 *  `MultipleComparisonAnalyzer` with per-problem final objectives via [mcbDataMap], and
 *  compute performance-profile data from captured traces via [performanceProfile].
 *
 *  @param dbName the database file name
 *  @param dbDirectory the directory holding the database file
 *  @param deleteIfExists true deletes an existing file first; the default (false)
 *  appends to it
 */
class BenchmarkResultsDb @JvmOverloads constructor(
    dbName: String,
    dbDirectory: Path = KSL.dbDir,
    deleteIfExists: Boolean = false
) : SQLiteDb(dbName, dbDirectory, deleteIfExists), BenchmarkResultSink {

    init {
        val missing = tableDefinitions().filterNot { containsTable(it.tableName, null) }.toSet()
        if (missing.isNotEmpty()) {
            createSimpleDbTables(missing)
        }
        // a file written before the column existed gains it, empty for its earlier runs; one that cannot be
        // changed (a read-only file) stays readable without it, and refuses writes
        if (columnNotNull("tblRun", RUN_EXHAUSTION_COLUMN) == null &&
            !executeCommand("ALTER TABLE tblRun ADD COLUMN $RUN_EXHAUSTION_COLUMN BOOLEAN")
        ) {
            logger.warn { "Benchmark database $label lacks tblRun.$RUN_EXHAUSTION_COLUMN and it could not be added; the file can be read but not written to." }
        }
    }

    /** True when tblRun lacks the exhaustion column, which could not be added to this file. */
    private val myRunLacksExhaustionColumn: Boolean by lazy {
        columnNotNull("tblRun", RUN_EXHAUSTION_COLUMN) == null
    }

    private val myJson = Json { encodeDefaults = true }

    private fun toJson(map: Map<String, Double>): String = myJson.encodeToString(map)

    private fun tagsToJson(map: Map<String, String>): String = myJson.encodeToString(map)

    /**
     *  Persists a complete benchmark summary: the experiment row, its problems, solver cases and
     *  their captured parameters, every cell run with its per-constraint and per-response detail,
     *  confirmation finalists, verification estimates, and (when captured) iteration traces and
     *  solver state keyed by run id.
     *
     *  Routed through this database's own [BenchmarkResultSink] implementation, so a summary saved
     *  in one call and an experiment streamed problem-by-problem travel the same code and cannot
     *  drift apart. A summary is by definition finished, so it never resumes into an unfinished
     *  record of the same name — it always gets a fresh experiment id.
     *
     *  @param summary the summary returned by a benchmark experiment's run()
     *  @param kslVersion an optional KSL version string recorded with the experiment
     *  @return the experiment id assigned to this summary within the database
     */
    fun saveSummary(summary: BenchmarkSummary, kslVersion: String? = null): Int {
        val header = BenchmarkSummaryHeader(
            experimentName = summary.experimentName,
            macroReplications = summary.macroReplications,
            replicationBudgetPerRun = summary.replicationBudgetPerRun,
            confirmationTopK = summary.confirmation?.topK,
            confirmationReplications = summary.confirmation?.replicationsPerCandidate,
            verificationReplications = summary.verificationReplications,
            numProblems = summary.problemResults.size,
            solverCaseDescriptions = summary.solverCaseDescriptions,
            startTime = summary.startTime,
            tracesCaptured = summary.traces.isNotEmpty(),
            solverStateCaptured = summary.traces.values.any { points ->
                points.any { it.solverState.isNotEmpty() }
            },
            kslVersion = kslVersion
        )
        val expId = beginExperiment(header, resume = false)
        for (pr in summary.problemResults) {
            val cellLabels = pr.runs.map { it.cellLabel }.toSet()
            problemCompleted(expId, pr, summary.traces.filterKeys { it in cellLabels })
        }
        endExperiment(expId, summary.endTime, summary.solverConfigurations)
        return expId
    }

    // ── BenchmarkResultSink ──────────────────────────────────────────────────

    /**
     *  Records the experiment, or finds the unfinished one of the same name when [resume] is true.
     *  The header's KSL version is recorded on a freshly created row. Resuming leaves the existing
     *  row's version untouched: it records the version the experiment started under, which is the
     *  one its earlier problems actually ran on.
     */
    override fun beginExperiment(header: BenchmarkSummaryHeader, resume: Boolean): Int {
        requireWritableSchema()
        if (resume) {
            val unfinished = unfinishedExperimentId(header.experimentName)
            if (unfinished != null) {
                logger.info {
                    "Resuming benchmark experiment '${header.experimentName}' as expId $unfinished"
                }
                return unfinished
            }
        }
        val expId = nextId("tblExperiment", "expId")
        insertOneOrFail(
            ExperimentTableData(
                expId = expId,
                expName = header.experimentName,
                startTime = header.startTime.toString(),
                // Empty until endExperiment closes the record. That emptiness IS the unfinished
                // marker a resume looks for, so it must not be given a placeholder value.
                endTime = "",
                replicationBudgetPerRun = header.replicationBudgetPerRun,
                macroReplications = header.macroReplications,
                numProblems = header.numProblems,
                numSolverCases = header.solverCaseDescriptions.size,
                confirmationTopK = header.confirmationTopK,
                confirmationReplications = header.confirmationReplications,
                verificationReplications = header.verificationReplications,
                tracesCaptured = header.tracesCaptured,
                solverStateCaptured = header.solverStateCaptured,
                kslVersion = header.kslVersion
            )
        )
        insertAllOrFail(
            header.solverCaseDescriptions.map { (label, description) ->
                SolverCaseTableData(expId, label, description)
            },
            "tblSolverCase"
        )
        return expId
    }

    override fun problemCompleted(
        expId: Int,
        result: ProblemBenchmarkResult,
        traces: Map<String, List<IterationTracePoint>>
    ) {
        requireWritableSchema()
        // One transaction for the whole problem: a failure part way rolls every row back, so
        // completedProblems never lists a problem whose rows are partial, and a resumed run redoes it.
        getConnection().use { con ->
            con.autoCommit = false
            try {
                saveProblem(con, expId, result)
                saveProblemConstraints(con, expId, result)
                val runIdByCell = saveRuns(con, expId, result)
                saveRunConstraintsAndResponses(con, runIdByCell, result)
                saveConfirmation(con, expId, result)
                saveVerification(con, expId, result)
                saveTraces(con, runIdByCell, traces)
                con.commit()
            } catch (e: Throwable) {
                runCatching { con.rollback() }.onFailure { e.addSuppressed(it) }
                throw e
            }
        }
    }

    override fun endExperiment(
        expId: Int,
        endTime: Instant,
        solverConfigurations: Map<String, Map<String, String>>
    ) {
        requireWritableSchema()
        insertAllOrFail(
            solverConfigurations.flatMap { (label, properties) ->
                properties.map { (paramName, paramValue) ->
                    SolverCaseParameterTableData(expId, label, paramName, paramValue)
                }
            },
            "tblSolverCaseParameter"
        )
        // Stamping the end time is what marks the record finished, so it is the last write.
        check(executeCommand("UPDATE tblExperiment SET endTime = '${endTime}' WHERE expId = $expId")) {
            "Stamping the end time of experiment $expId failed; the database logged the SQLException. " +
                    "The experiment remains marked unfinished."
        }
    }

    override fun completedProblems(expName: String): Set<String> {
        val expId = unfinishedExperimentId(expName) ?: return emptySet()
        return problems(expId).map { it.problemName }.toSet()
    }

    /**
     *  The id of an unfinished experiment of this name — one whose end time was never stamped,
     *  because its run was interrupted. Null when no such record exists, which includes the ordinary
     *  case of every same-named experiment having completed.
     *
     *  The most recent is chosen when several are unfinished, so a second interruption resumes the
     *  latest attempt rather than an older abandoned one.
     */
    private fun unfinishedExperimentId(expName: String): Int? {
        return experiments()
            .filter { it.expName == expName && it.endTime.isEmpty() }
            .maxByOrNull { it.expId }
            ?.expId
    }

    // ── Per-problem writers ──────────────────────────────────────────────────

    private fun saveProblem(con: Connection, expId: Int, pr: ProblemBenchmarkResult) {
        insertOneOrFail(
            con,
            ProblemTableData(
                expId = expId,
                problemName = pr.problemName,
                dimension = pr.dimension,
                optimizationType = pr.optimizationType.name,
                numResponseConstraints = pr.numResponseConstraints,
                tagsJson = if (pr.tags.isEmpty()) null else tagsToJson(pr.tags),
                referenceType = pr.gapType?.takeIf { it != ksl.simopt.benchmark.GapType.BEST_FOUND }?.name,
                referenceObjective = pr.gapBasisObjective?.takeIf {
                    pr.gapType != ksl.simopt.benchmark.GapType.BEST_FOUND
                },
                referenceInputsJson = null,
                gapType = pr.gapType?.name,
                gapBasisObjective = pr.gapBasisObjective,
                winnerInputsJson = pr.winner?.let { toJson(it.inputMap.toMap()) },
                winnerObjective = pr.winner?.average
            )
        )
    }

    private fun saveProblemConstraints(con: Connection, expId: Int, pr: ProblemBenchmarkResult) {
        insertAllOrFail(
            con,
            pr.responseConstraints.map { rc ->
                ProblemConstraintTableData(
                    expId = expId,
                    problemName = pr.problemName,
                    responseName = rc.responseName,
                    rhsValue = rc.rhsValue,
                    inequalityType = rc.inequalityType.name,
                    target = rc.target,
                    tolerance = rc.tolerance
                )
            },
            "tblProblemConstraint"
        )
    }

    private fun saveRuns(con: Connection, expId: Int, pr: ProblemBenchmarkResult): Map<String, Int> {
        var runId = nextId(con, "tblRun", "runId")
        val runIdByCell = mutableMapOf<String, Int>()
        val rows = mutableListOf<RunTableData>()
        for (run in pr.runs) {
            runIdByCell[run.cellLabel] = runId
            rows.add(
                RunTableData(
                    runId = runId,
                    expId = expId,
                    problemName = run.problemName,
                    solverLabel = run.solverLabel,
                    repNum = run.repNum,
                    cellLabel = run.cellLabel,
                    status = run.status.name,
                    startingPointJson = toJson(run.startingPoint),
                    bestInputsJson = toJson(run.bestInputs),
                    bestObjective = run.bestObjective,
                    bestPenalizedObjective = run.bestPenalizedObjective,
                    bestValid = run.isBestValid,
                    inputFeasible = run.isInputFeasible,
                    responseConstraintViolation = run.responseConstraintViolation,
                    numOracleCalls = run.numOracleCalls,
                    numReplicationsRequested = run.numReplicationsRequested,
                    totalIterations = run.totalIterations,
                    wallClockMillis = run.wallClockMillis,
                    cpuTimeMillis = run.cpuTimeMillis,
                    gap = run.gap,
                    gapType = run.gapType?.name,
                    errorMessage = run.errorMessage,
                    substreamsConsumed = run.substreamsConsumed,
                    substreamOverrun = run.substreamOverrun,
                    substreamsExhausted = run.substreamsExhausted
                )
            )
            runId++
        }
        insertAllOrFail(con, rows, "tblRun")
        return runIdByCell
    }

    /**
     *  Writes both per-run detail tables in one pass over the cells, since they share the run id
     *  assigned by `saveRuns` and differ only in what they project from the same best solution.
     */
    private fun saveRunConstraintsAndResponses(
        con: Connection,
        runIdByCell: Map<String, Int>,
        pr: ProblemBenchmarkResult
    ) {
        val constraintRows = mutableListOf<RunConstraintTableData>()
        val responseRows = mutableListOf<RunResponseTableData>()
        for (run in pr.runs) {
            val runId = runIdByCell[run.cellLabel] ?: continue
            for (assessment in run.responseConstraintAssessments) {
                constraintRows.add(
                    RunConstraintTableData(
                        runId = runId,
                        responseName = assessment.responseName,
                        estimate = assessment.estimate,
                        violation = assessment.violation,
                        ciUpperLimit = assessment.ciUpperLimit,
                        feasibleAtCI = assessment.isFeasibleAtCI
                    )
                )
            }
            for ((responseName, estimate) in run.responseEstimates) {
                responseRows.add(
                    RunResponseTableData(
                        runId = runId,
                        responseName = responseName,
                        average = estimate.average,
                        variance = estimate.variance.orNullIfNaN(),
                        count = estimate.count
                    )
                )
            }
        }
        insertAllOrFail(con, constraintRows, "tblRunConstraint")
        insertAllOrFail(con, responseRows, "tblRunResponse")
    }

    private fun saveConfirmation(con: Connection, expId: Int, pr: ProblemBenchmarkResult) {
        val outcome = pr.confirmation ?: return
        // Written for every problem whose confirmation stage ran, including one whose
        // finalists collapsed to a single point and produced no candidate rows below.
        insertOneOrFail(
            con,
            ConfirmationSummaryTableData(
                expId = expId,
                problemName = pr.problemName,
                numCandidates = outcome.numCandidates,
                numConfidentlyFeasible = outcome.numConfidentlyFeasible,
                selectionDegenerate = outcome.selectionDegenerate,
                numConfidentlyFeasibleAfterScreening = outcome.numConfidentlyFeasibleAfterScreening,
                numOracleCalls = outcome.numOracleCalls,
                numReplicationsRequested = outcome.numReplicationsRequested
            )
        )
        insertAllOrFail(
            con,
            outcome.confirmedSolutions.mapIndexed { index, solution ->
                ConfirmationTableData(
                    expId = expId,
                    problemName = pr.problemName,
                    candidateNum = index + 1,
                    inputsJson = toJson(solution.inputMap.toMap()),
                    objective = solution.average,
                    penalizedObjective = solution.recordedPenalizedObjFncValue,
                    numReplications = solution.count,
                    isWinner = solution.inputMap == outcome.winner.inputMap
                )
            },
            "tblConfirmation"
        )
    }

    private fun saveVerification(con: Connection, expId: Int, pr: ProblemBenchmarkResult) {
        val verification = pr.verification ?: return
        val inputsJson = toJson(verification.inputMap.toMap())
        val estimates = listOf(verification.estimatedObjFnc) + verification.responseEstimates
        insertAllOrFail(
            con,
            estimates.map { estimate ->
                VerificationTableData(
                    expId = expId,
                    problemName = pr.problemName,
                    responseName = estimate.name,
                    inputsJson = inputsJson,
                    average = estimate.average,
                    variance = estimate.variance.orNullIfNaN(),
                    count = estimate.count
                )
            },
            "tblVerification"
        )
    }

    private fun saveTraces(
        con: Connection,
        runIdByCell: Map<String, Int>,
        traces: Map<String, List<IterationTracePoint>>
    ) {
        val rows = mutableListOf<IterationTraceTableData>()
        val stateRows = mutableListOf<IterationTraceStateTableData>()
        for ((cellLabel, points) in traces) {
            val runId = runIdByCell[cellLabel] ?: continue
            for (point in points) {
                rows.add(
                    IterationTraceTableData(
                        runId = runId,
                        iteration = point.iteration,
                        cumulativeReplications = point.cumulativeReplications,
                        bestPenalizedObjective = point.bestPenalizedObjective
                    )
                )
                for ((stateName, stateValue) in point.solverState) {
                    // A solver reporting an unmeasurable quantity says so with NaN, which SQLite
                    // stores as null. Keeping the row preserves the fact that the solver was asked
                    // and answered; dropping it would look like the measurement never existed.
                    stateRows.add(
                        IterationTraceStateTableData(
                            runId = runId,
                            iteration = point.iteration,
                            stateName = stateName,
                            stateValue = stateValue.orNullIfNaN()
                        )
                    )
                }
            }
        }
        insertAllOrFail(con, rows, "tblIterationTrace")
        insertAllOrFail(con, stateRows, "tblIterationTraceState")
    }

    // ── Typed extraction, one per table ──────────────────────────────────────

    /** All experiment rows. */
    fun experiments(): List<ExperimentTableData> {
        return selectTableDataIntoDbData(::ExperimentTableData)
    }

    /** Problem rows, optionally restricted to one experiment. */
    fun problems(expId: Int? = null): List<ProblemTableData> {
        return selectTableDataIntoDbData(::ProblemTableData).filter { expId == null || it.expId == expId }
    }

    /** Solver case rows, optionally restricted to one experiment. */
    fun solverCases(expId: Int? = null): List<SolverCaseTableData> {
        return selectTableDataIntoDbData(::SolverCaseTableData).filter { expId == null || it.expId == expId }
    }

    /** Solver case parameter rows, optionally restricted to one experiment. */
    fun solverCaseParameters(expId: Int? = null): List<SolverCaseParameterTableData> {
        return selectTableDataIntoDbData(::SolverCaseParameterTableData).filter { expId == null || it.expId == expId }
    }

    /** Run rows, optionally restricted to one experiment. */
    fun runs(expId: Int? = null): List<RunTableData> {
        val rows = if (myRunLacksExhaustionColumn) runsWithoutExhaustionColumn() else selectTableDataIntoDbData(::RunTableData)
        return rows.filter { expId == null || it.expId == expId }
    }

    /** The runs of a file whose tblRun lacks the exhaustion column, which reads as null for each. */
    private fun runsWithoutExhaustionColumn(): List<RunTableData> {
        val rowSet = fetchCachedRowSet("SELECT *, NULL AS $RUN_EXHAUSTION_COLUMN FROM tblRun") ?: return emptyList()
        val list = mutableListOf<RunTableData>()
        for (row in ResultSetRowIterator(rowSet)) {
            list.add(RunTableData().also { it.setPropertyValues(row) })
        }
        return list
    }

    /**
     *  Per-constraint rows for an experiment's cells: what each cell's best achieved against each
     *  response constraint. Restricted to one experiment by joining through its run ids.
     */
    fun runConstraints(expId: Int? = null): List<RunConstraintTableData> {
        val all = selectTableDataIntoDbData(::RunConstraintTableData)
        if (expId == null) {
            return all
        }
        val runIds = runs(expId).map { it.runId }.toSet()
        return all.filter { it.runId in runIds }
    }

    /**
     *  Per-response estimate rows for an experiment's cells — the average, variance and count that
     *  make a selection replayable offline. Restricted to one experiment by joining through its
     *  run ids.
     */
    fun runResponses(expId: Int? = null): List<RunResponseTableData> {
        val all = selectTableDataIntoDbData(::RunResponseTableData)
        if (expId == null) {
            return all
        }
        val runIds = runs(expId).map { it.runId }.toSet()
        return all.filter { it.runId in runIds }
    }

    /** The response constraints of an experiment's problems, as the problems define them. */
    fun problemConstraints(expId: Int? = null): List<ProblemConstraintTableData> {
        return selectTableDataIntoDbData(::ProblemConstraintTableData)
            .filter { expId == null || it.expId == expId }
    }

    /** Confirmation rows, optionally restricted to one experiment. */
    fun confirmations(expId: Int? = null): List<ConfirmationTableData> {
        return selectTableDataIntoDbData(::ConfirmationTableData).filter { expId == null || it.expId == expId }
    }

    /**
     *  Confirmation summary rows, optionally restricted to one experiment. One row per problem
     *  whose confirmation stage ran; `selectionDegenerate` marks a problem whose winner was
     *  chosen by constraint violation alone, with the objective unused.
     */
    fun confirmationSummaries(expId: Int? = null): List<ConfirmationSummaryTableData> {
        return selectTableDataIntoDbData(::ConfirmationSummaryTableData)
            .filter { expId == null || it.expId == expId }
    }

    /** Verification rows, optionally restricted to one experiment. */
    fun verifications(expId: Int? = null): List<VerificationTableData> {
        return selectTableDataIntoDbData(::VerificationTableData).filter { expId == null || it.expId == expId }
    }

    /** Iteration-trace rows, optionally restricted to one experiment's runs. */
    fun traces(expId: Int? = null): List<IterationTraceTableData> {
        val all = selectTableDataIntoDbData(::IterationTraceTableData)
        if (expId == null) {
            return all
        }
        val runIds = runs(expId).map { it.runId }.toSet()
        return all.filter { it.runId in runIds }
    }

    /**
     *  Solver-state rows for an experiment's captured traces, in long format — one row per
     *  (run, iteration, state name). Empty when the experiment did not capture solver state;
     *  `tblExperiment.solverStateCaptured` distinguishes that from a study whose solvers published
     *  nothing.
     */
    fun traceStates(expId: Int? = null): List<IterationTraceStateTableData> {
        val all = selectTableDataIntoDbData(::IterationTraceStateTableData)
        if (expId == null) {
            return all
        }
        val runIds = runs(expId).map { it.runId }.toSet()
        return all.filter { it.runId in runIds }
    }

    // ── Post-processing feeds ────────────────────────────────────────────────

    /**
     *  The multiple-comparison feed for one problem of one experiment: solver case
     *  label mapped to the final objective values (or gaps) across the completed,
     *  valid macro-replications, ordered by replication number.
     *
     *  A `MultipleComparisonAnalyzer` requires the same number of observations per
     *  alternative; when cells failed, filter or trim the returned arrays before
     *  constructing the analyzer.
     *
     *  @param expId the experiment id
     *  @param problemName the problem's name
     *  @param useGaps when true the arrays hold the recorded optimality gaps instead of
     *  raw objective values (NaN for runs without a gap)
     */
    fun mcbDataMap(expId: Int, problemName: String, useGaps: Boolean = false): Map<String, DoubleArray> {
        return mcbDataMap(listOf(expId), problemName, useGaps)
    }

    /**
     *  The multiple-comparison feed for one problem pooled across several experiments — the
     *  blocks of one study, run as separate experiments so that a long run can be checkpointed
     *  and resumed. Solver case label mapped to the final objective values (or gaps) across the
     *  completed, valid macro-replications of every supplied experiment, ordered by replication
     *  number.
     *
     *  The experiments must be blocks of the SAME study: a (solver, macro-replication) pair may
     *  appear at most once across them. Pooling unrelated experiments, or the same block twice,
     *  would silently double the sample and report intervals far tighter than the data supports,
     *  so it is rejected rather than averaged over.
     *
     *  @param expIds the experiment ids to pool; must not be empty
     *  @param problemName the problem's name
     *  @param useGaps when true the arrays hold the recorded optimality gaps instead of
     *  raw objective values (NaN for runs without a gap)
     */
    fun mcbDataMap(
        expIds: Collection<Int>,
        problemName: String,
        useGaps: Boolean = false
    ): Map<String, DoubleArray> {
        require(expIds.isNotEmpty()) { "At least one experiment id must be supplied" }
        val idSet = expIds.toSet()
        val rows = selectTableDataIntoDbData(::RunTableData).filter {
            it.expId in idSet && it.problemName == problemName && it.status == "COMPLETED" && it.bestValid
        }
        val duplicates = rows.groupBy { it.solverLabel to it.repNum }.filterValues { it.size > 1 }
        require(duplicates.isEmpty()) {
            "Experiments $expIds are not disjoint blocks of one study: problem '$problemName' has " +
                    "repeated (solver, macro-replication) pairs ${duplicates.keys}"
        }
        return rows.groupBy { it.solverLabel }.mapValues { (_, list) ->
            list.sortedBy { it.repNum }
                .map { if (useGaps) it.gap ?: Double.NaN else it.bestObjective }
                .toDoubleArray()
        }
    }

    /**
     *  A `MultipleComparisonAnalyzer` over one problem's final objectives (see
     *  [mcbDataMap]); null when the data cannot support a multiple comparison — fewer than
     *  two solver cases with complete data, unequal numbers of observations across the
     *  cases, or fewer than two observations per case.
     */
    fun mcbAnalyzer(expId: Int, problemName: String, useGaps: Boolean = false): MultipleComparisonAnalyzer? {
        return mcbAnalyzer(listOf(expId), problemName, useGaps)
    }

    /**
     *  A `MultipleComparisonAnalyzer` over one problem's final objectives pooled across the
     *  blocks of one study (see the pooled [mcbDataMap]); null when the data cannot support a
     *  multiple comparison — fewer than two solver cases with complete data, unequal numbers of
     *  observations across the cases, or fewer than two observations per case.
     */
    fun mcbAnalyzer(
        expIds: Collection<Int>,
        problemName: String,
        useGaps: Boolean = false
    ): MultipleComparisonAnalyzer? {
        val dataMap = mcbDataMap(expIds, problemName, useGaps)
        if (dataMap.size < 2) {
            return null
        }
        val sizes = dataMap.values.map { it.size }.toSet()
        if (sizes.size != 1) {
            return null
        }
        // A single macro-replication per solver leaves no degrees of freedom: the analyzer's
        // interval arithmetic uses (number of observations - 1), which StudentT rejects below 1.
        // Decline the analysis rather than throwing from deep inside it, so that a study whose
        // compute has already been spent still reports its runs.
        if (sizes.first() < 2) {
            return null
        }
        return MultipleComparisonAnalyzer(dataMap, responseName = problemName)
    }

    /**
     *  Performance-profile data across an experiment's traced runs: for each solver
     *  case and each budget fraction on a grid, the fraction of (problem, macro-rep)
     *  cells whose best penalized objective reached the problem's gap basis plus tau
     *  within that fraction of the replication budget.
     *
     *  Requires captured iteration traces and problems with a gap basis; runs without
     *  either are excluded. The solve test compares the (minimization-oriented)
     *  penalized objective against the oriented basis plus tau, which equals the raw
     *  objective comparison for problems without response constraints.
     *
     *  @param expId the experiment id
     *  @param tau the solve tolerance above the gap basis; must be non-negative
     *  @param numPoints the number of budget-fraction grid points in (0, 1]
     */
    fun performanceProfile(expId: Int, tau: Double, numPoints: Int = 20): List<PerformanceProfilePoint> {
        return performanceProfile(listOf(expId), tau, numPoints)
    }

    /**
     *  Performance-profile data pooled across the blocks of one study (see the pooled
     *  [mcbDataMap]). The blocks must share a replication budget, since the profile's x-axis is
     *  the fraction of that budget; pooling experiments with different budgets would put
     *  incomparable cells on one axis.
     *
     *  Each problem needs one solve threshold across the whole pooled set. Problems measured
     *  against a reference solution already carry the same basis in every block and it is used
     *  directly. A problem with no reference is gapped against the best objective found within
     *  its experiment, so the blocks disagree — the basis is then recomputed as the best across
     *  every pooled run of that problem, which is the value a single unblocked run would have
     *  recorded. With one experiment there is nothing to disagree with, so a single-experiment
     *  profile is unchanged.
     *
     *  @param expIds the experiment ids to pool; must not be empty
     *  @param tau the solve tolerance above the gap basis; must be non-negative
     *  @param numPoints the number of budget-fraction grid points in (0, 1]
     */
    fun performanceProfile(
        expIds: Collection<Int>,
        tau: Double,
        numPoints: Int = 20
    ): List<PerformanceProfilePoint> {
        require(expIds.isNotEmpty()) { "At least one experiment id must be supplied" }
        require(tau >= 0.0) { "tau must be >= 0.0" }
        require(numPoints >= 1) { "numPoints must be >= 1" }
        val idSet = expIds.toSet()
        val pooled = experiments().filter { it.expId in idSet }
        if (pooled.isEmpty()) return emptyList()
        val budgets = pooled.map { it.replicationBudgetPerRun }.toSet()
        require(budgets.size == 1) {
            "Experiments $expIds do not share a replication budget (found $budgets); the profile's " +
                    "budget fraction would not be comparable across them"
        }
        val budget = budgets.first().toDouble()
        val allRuns = selectTableDataIntoDbData(::RunTableData).filter { it.expId in idSet }
        val problemRows = selectTableDataIntoDbData(::ProblemTableData).filter { it.expId in idSet }
        val runIds = allRuns.map { it.runId }.toSet()
        val tracesByRun = selectTableDataIntoDbData(::IterationTraceTableData)
            .filter { it.runId in runIds }
            .groupBy { it.runId }

        // one threshold per problem across the whole pooled set
        val orientationByProblem = mutableMapOf<String, Double>()
        val thresholdByProblem = mutableMapOf<String, Double>()
        for ((problemName, rows) in problemRows.groupBy { it.problemName }) {
            val orientation = if (rows.first().optimizationType == "MAXIMIZE") -1.0 else 1.0
            orientationByProblem[problemName] = orientation
            val bases = rows.mapNotNull { it.gapBasisObjective }.toSet()
            val basis = when {
                bases.isEmpty() -> null
                bases.size == 1 -> bases.first()
                else -> {
                    require(rows.all { it.gapType == "BEST_FOUND" }) {
                        "Problem '$problemName' is measured against a reference solution but the " +
                                "pooled experiments $expIds disagree on its basis $bases"
                    }
                    allRuns.filter { it.problemName == problemName && it.status == "COMPLETED" && it.bestValid }
                        .minOfOrNull { orientation * it.bestObjective }
                        ?.let { it * orientation }
                }
            }
            if (basis != null) {
                thresholdByProblem[problemName] = orientation * basis + tau
            }
        }

        val solveFractions = mutableListOf<Pair<String, Double?>>()
        for (run in allRuns) {
            if (run.status != "COMPLETED") continue
            val threshold = thresholdByProblem[run.problemName] ?: continue
            val trace = tracesByRun[run.runId] ?: continue
            val solvedAt = trace.sortedBy { it.iteration }
                .firstOrNull { it.bestPenalizedObjective <= threshold }
                ?.cumulativeReplications
            solveFractions.add(run.solverLabel to solvedAt?.let { it / budget })
        }
        val profile = mutableListOf<PerformanceProfilePoint>()
        for ((label, cells) in solveFractions.groupBy({ it.first }, { it.second })) {
            for (k in 1..numPoints) {
                val fraction = k.toDouble() / numPoints
                val solved = cells.count { it != null && it <= fraction }
                profile.add(PerformanceProfilePoint(label, fraction, solved.toDouble() / cells.size))
            }
        }
        return profile
    }

    // ── Write guards ─────────────────────────────────────────────────────────

    /**
     *  Inserts every row or fails. The shared insert routine catches the SQLException, logs it at
     *  warn level and returns 0, and a benchmark run that ignored that return value once produced
     *  an empty solver-state table beside a flag saying state was captured, with nothing in its logs
     *  to say so. A benchmark database that silently loses rows misrepresents itself, so here a short
     *  count stops the run.
     */
    private fun <T : ksl.utilities.io.dbutil.DbTableData> insertAllOrFail(rows: List<T>, tableName: String) {
        if (rows.isEmpty()) return
        val inserted = insertAllDbDataIntoTable(rows, tableName)
        check(inserted == rows.size) {
            "Writing ${rows.size} rows to $tableName inserted $inserted; the database logged the " +
                    "SQLException above. Nothing from this batch was committed to $tableName."
        }
    }

    /** As `insertAllOrFail`, for a single row. */
    private fun <T : ksl.utilities.io.dbutil.DbTableData> insertOneOrFail(row: T) {
        val inserted = insertDbDataIntoTable(row)
        check(inserted == 1) {
            "Writing a row to ${row.tableName} failed; the database logged the SQLException above."
        }
    }

    /**
     *  As `insertAllOrFail`, within the transaction held on [con]: a refused batch throws, and the
     *  caller rolls the transaction back, so nothing written on [con] is committed.
     */
    private fun <T : ksl.utilities.io.dbutil.DbTableData> insertAllOrFail(con: Connection, rows: List<T>, tableName: String) {
        if (rows.isEmpty()) return
        val inserted = try {
            insertAllDbDataIntoTable(con, rows, tableName)
        } catch (e: SQLException) {
            throw IllegalStateException(
                "Writing ${rows.size} rows to $tableName failed: ${e.message} Nothing of this problem was committed.", e
            )
        }
        check(inserted == rows.size) {
            "Writing ${rows.size} rows to $tableName inserted $inserted. Nothing of this problem was committed."
        }
    }

    /** As `insertAllOrFail` on a connection, for a single row. */
    private fun <T : ksl.utilities.io.dbutil.DbTableData> insertOneOrFail(con: Connection, row: T) {
        try {
            insertDbDataIntoTable(con, row)
        } catch (e: SQLException) {
            throw IllegalStateException(
                "Writing a row to ${row.tableName} failed: ${e.message} Nothing of this problem was committed.", e
            )
        }
    }

    /**
     *  The columns of this file that R1.7 created NOT NULL although they must hold a NaN-derived
     *  null, listed as "table.column". Empty for a file created by this version.
     */
    private val myNotNullLegacyColumns: List<String> by lazy {
        NULLABLE_COLUMNS.filter { (table, column) -> columnNotNull(table, column) == true }
            .map { (table, column) -> "$table.$column" }
    }

    /** Columns added after R1.7 that a file created by R1.7 does not have. */
    private val myMissingColumns: List<String> by lazy {
        ADDED_COLUMNS.filter { (table, column) -> columnNotNull(table, column) == null }
            .map { (table, column) -> "$table.$column" }
    }

    /** Whether the column is NOT NULL, or null when the table has no such column. */
    private fun columnNotNull(tableName: String, columnName: String): Boolean? {
        val rowSet = fetchCachedRowSet("PRAGMA table_info($tableName)") ?: return null
        while (rowSet.next()) {
            if (rowSet.getString("name").equals(columnName, ignoreCase = true)) {
                return rowSet.getInt("notnull") == 1
            }
        }
        return null
    }

    /**
     *  Refuses to write to a file whose schema cannot store what this version writes. Reading such
     *  a file is unaffected, so its results stay available; only writing, including resuming, is
     *  refused, and at the first write rather than hours into a run.
     */
    private fun requireWritableSchema() {
        check(!myRunLacksExhaustionColumn) {
            "This benchmark database lacks the column tblRun.$RUN_EXHAUSTION_COLUMN, which could not be added " +
                    "when it was opened (a read-only file?). Its results are readable; open it where it can " +
                    "be written to, or start a new database file."
        }
        check(myNotNullLegacyColumns.isEmpty() && myMissingColumns.isEmpty()) {
            "This benchmark database was created by KSL R1.7, whose schema cannot store what this " +
                    "version writes (NOT NULL: ${myNotNullLegacyColumns.joinToString().ifEmpty { "none" }}; " +
                    "missing: ${myMissingColumns.joinToString().ifEmpty { "none" }}). " +
                    "Its results are intact and readable, but it cannot be written to or resumed. " +
                    "Start a new database file."
        }
    }

    private fun Double.orNullIfNaN(): Double? = if (isNaN()) null else this

    private fun nextId(tableName: String, columnName: String): Int {
        val rowSet = fetchCachedRowSet("SELECT MAX($columnName) FROM $tableName") ?: return 1
        return if (rowSet.next()) rowSet.getInt(1) + 1 else 1
    }

    /** As `nextId`, read on [con], so it counts the rows its transaction has written but not committed. */
    private fun nextId(con: Connection, tableName: String, columnName: String): Int {
        con.createStatement().use { stmt ->
            stmt.executeQuery("SELECT MAX($columnName) FROM $tableName").use { rs ->
                return if (rs.next()) rs.getInt(1) + 1 else 1
            }
        }
    }

    companion object {

        /** Fresh table-definition prototypes for the benchmark schema. */
        val logger: KLogger = KotlinLogging.logger {}

        /** The tblRun column added in place to files written before it existed. */
        private const val RUN_EXHAUSTION_COLUMN = "substreamsExhausted"

        /** Columns that hold null for a NaN value, and so must not be NOT NULL. */
        private val NULLABLE_COLUMNS: List<Pair<String, String>> = listOf(
            "tblIterationTraceState" to "stateValue",
            "tblRunResponse" to "variance",
            "tblVerification" to "variance"
        )

        /** Columns added in R1.7.1, which a file created by R1.7 lacks. */
        private val ADDED_COLUMNS: List<Pair<String, String>> = listOf(
            "tblRun" to "substreamsConsumed",
            "tblRun" to "substreamOverrun"
        )

        fun tableDefinitions(): Set<ksl.utilities.io.dbutil.DbTableData> {
            return setOf(
                ExperimentTableData(),
                ProblemTableData(),
                SolverCaseTableData(),
                SolverCaseParameterTableData(),
                RunTableData(),
                RunConstraintTableData(),
                RunResponseTableData(),
                ProblemConstraintTableData(),
                ConfirmationTableData(),
                ConfirmationSummaryTableData(),
                IterationTraceTableData(),
                IterationTraceStateTableData(),
                VerificationTableData()
            )
        }
    }
}

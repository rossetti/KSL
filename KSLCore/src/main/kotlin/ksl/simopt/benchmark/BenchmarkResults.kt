package ksl.simopt.benchmark

import kotlin.time.Instant
import ksl.simopt.evaluator.EstimatedResponse
import ksl.simopt.evaluator.ResponseConstraintAssessment
import ksl.simopt.evaluator.Solution
import ksl.simopt.problem.OptimizationType
import ksl.simopt.problem.ResponseConstraint
import ksl.simopt.solvers.concurrent.ConfirmationOptions
import ksl.simopt.solvers.concurrent.ConfirmationOutcome
import ksl.simopt.solvers.concurrent.MemberStatus

/**
 *  One point of a cell's iteration trace: the solver's progress at the end of an
 *  iteration, recorded when the experiment captures traces. Iteration 0 is the
 *  initialized state before the first main iteration.
 *
 *  @param iteration the solver's iteration counter at the snapshot
 *  @param cumulativeReplications the solver's cumulative requested replications at the
 *  snapshot — the x-axis for budget-normalized convergence plots
 *  @param bestPenalizedObjective the penalized objective (minimization-oriented) of the
 *  best solution found so far
 *  @param solverState the solver's algorithm-specific state at the snapshot, keyed by the
 *  names the solver chose — a swarm's diameter, a population's diversity, a reference
 *  distribution's coefficient of variation. These are the direct measurements of premature
 *  convergence, and the solvers emit them every iteration whether or not anyone records
 *  them. Empty unless the experiment captured solver state, and for solvers that publish
 *  none.
 */
data class IterationTracePoint(
    val iteration: Int,
    val cumulativeReplications: Int,
    val bestPenalizedObjective: Double,
    val solverState: Map<String, Double> = emptyMap()
)

/**
 *  The recorded outcome of one benchmark cell: one solver configuration run once
 *  (one macro-replication) on one problem under the experiment's replication budget.
 *
 *  Objective values are reported on the problem's natural (model) scale except for
 *  the penalized objective, which is the solver's internal minimization-oriented
 *  value (maximization problems are negated internally). The gap is oriented so that
 *  larger is worse and the reference (or the experiment-best for `GapType.BEST_FOUND`)
 *  gaps to zero; a negative gap means the run beat a best-known reference.
 *
 *  @param experimentName the owning experiment's name
 *  @param problemName the problem case's name
 *  @param solverLabel the solver case's label
 *  @param repNum the 1-based macro-replication number
 *  @param cellLabel the unique cell label ("problem_solver_rN"); also the solver's name
 *  @param status the cell's lifecycle outcome (completed, failed, stopped before start)
 *  @param startingPoint the common starting point the cell's solver was given
 *  @param bestInputs the best design point the solver found (the problem's bad solution
 *  when the cell failed — see the isBestValid flag)
 *  @param bestObjective the estimated objective value at the best point (model scale)
 *  @param bestPenalizedObjective the solver-internal penalized objective at the best point
 *  @param isBestValid false when the best solution is a placeholder from a failed or
 *  never-started cell
 *  @param isInputFeasible whether the best point satisfies the problem's input ranges
 *  and deterministic constraints
 *  @param responseConstraintViolation the total response-constraint violation at the
 *  best point (zero when response-feasible or the problem has no response constraints)
 *  @param responseEstimates the best point's estimate for every response of the problem,
 *  keyed by response name, including the objective. These are what a selection rule needs
 *  in order to be replayed offline: with the average, variance and count of each response
 *  preserved, a solution sufficient for ranking can be rebuilt without re-simulating.
 *  @param responseConstraintAssessments the best point's per-constraint assessment, in the
 *  problem's constraint order. The aggregate `responseConstraintViolation` above cannot say
 *  WHICH constraint bound; this can. Empty when the problem has no response constraints.
 *  @param numOracleCalls the solver's cumulative oracle-call count
 *  @param numReplicationsRequested the solver's cumulative requested replications — the
 *  actual budget consumption used for normalization
 *  @param totalIterations the solver's iteration count, when the solver ran
 *  @param wallClockMillis the solver's execution time in milliseconds, when tracked
 *  @param cpuTimeMillis the CPU time the cell's worker thread spent running the solver,
 *  in milliseconds. Portable across machines in a way wall clock is not, because it does
 *  not depend on the worker count or on what else the machine was doing. Counts only the
 *  worker thread, so work an evaluator delegates elsewhere is excluded. Null when the cell
 *  never ran or the JVM does not report per-thread CPU time.
 *  @param gap the optimality gap of the best objective against the problem's gap basis
 *  @param gapType the basis the gap was computed against
 *  @param errorMessage the failure cause when the cell failed; null otherwise
 *  @param substreamsConsumed the sub-streams the cell took from its blocks; null when not tracked
 *  @param substreamBlockSize the size of each of the cell's sub-stream blocks; null when not tracked
 *  @param substreamsExhausted true when the cell ran out of sub-streams, which stopped its solver
 *  early and so cut the cell short; null when not tracked
 */
data class BenchmarkRunResult(
    val experimentName: String,
    val problemName: String,
    val solverLabel: String,
    val repNum: Int,
    val cellLabel: String,
    val status: MemberStatus,
    val startingPoint: Map<String, Double>,
    val bestInputs: Map<String, Double>,
    val bestObjective: Double,
    val bestPenalizedObjective: Double,
    val isBestValid: Boolean,
    val isInputFeasible: Boolean,
    val responseConstraintViolation: Double,
    val responseEstimates: Map<String, EstimatedResponse>,
    val responseConstraintAssessments: List<ResponseConstraintAssessment>,
    val numOracleCalls: Int,
    val numReplicationsRequested: Int,
    val totalIterations: Int?,
    val wallClockMillis: Long?,
    val cpuTimeMillis: Long?,
    val gap: Double?,
    val gapType: GapType?,
    val errorMessage: String? = null,
    val substreamsConsumed: Long? = null,
    val substreamBlockSize: Int? = null,
    val substreamsExhausted: Boolean? = null
) {
    /**
     *  True when the cell consumed more sub-streams than its first block, and so continued on
     *  further blocks of its own; null when consumption was not tracked. Its streams still do not
     *  overlap another cell's.
     */
    val substreamOverrun: Boolean?
        get() = if (substreamsConsumed == null || substreamBlockSize == null) null
        else substreamsConsumed > substreamBlockSize
}

/**
 *  The recorded outcome of all cells of one problem within a benchmark experiment,
 *  plus the problem-level confirmation stage and the gap basis shared by the runs.
 *
 *  @param problemName the problem case's name
 *  @param tags the problem case's descriptive tags
 *  @param dimension the number of input (decision) variables
 *  @param optimizationType whether the problem minimizes or maximizes
 *  @param numResponseConstraints the number of response constraints (zero means the
 *  problem is unconstrained apart from input ranges)
 *  @param responseConstraints the problem's response constraints as defined, so the record
 *  says what a run had to meet and not only what it achieved. Carried here rather than read
 *  back off a winning solution, which does not exist when every cell of a problem failed.
 *  @param runs the cell results, in deterministic cell order (solver case major,
 *  macro-replication minor)
 *  @param confirmation the CRN confirmation outcome across the problem's finalists;
 *  null when confirmation was disabled, no cell produced a valid candidate, or a run of it
 *  was larger than the problem's sub-stream block
 *  @param winner the winning solution for the problem: the confirmation winner when
 *  confirmation ran, otherwise the best valid solution by point estimate; null when
 *  every cell failed
 *  @param verification the winner's point re-simulated at the experiment's verification
 *  replication count; null when verification was disabled, there was no winner, or its
 *  run was larger than the problem's sub-stream block
 *  @param gapBasisObjective the objective value runs were gapped against; null when no
 *  reference exists and no run produced a valid solution
 *  @param gapType the kind of basis the gaps were computed against
 */
data class ProblemBenchmarkResult(
    val problemName: String,
    val tags: Map<String, String>,
    val dimension: Int,
    val optimizationType: OptimizationType,
    val numResponseConstraints: Int,
    val responseConstraints: List<ResponseConstraint>,
    val runs: List<BenchmarkRunResult>,
    val confirmation: ConfirmationOutcome?,
    val winner: Solution?,
    val verification: Solution?,
    val gapBasisObjective: Double?,
    val gapType: GapType?
)

/**
 *  The in-memory result of a benchmark experiment: one entry per problem, in problem
 *  order, each holding its cell-level run records, confirmation outcome, and gap basis.
 *
 *  @param experimentName the experiment's name
 *  @param macroReplications the number of macro-replications per (problem, solver) pair
 *  @param replicationBudgetPerRun the per-cell replication budget
 *  @param startTime when the experiment's run() began
 *  @param endTime when the experiment's run() completed
 *  @param problemResults the per-problem results of this pass, in the experiment's problem
 *  order; empty when the experiment does not retain results, which then are only in its sink
 *  @param solverCaseDescriptions solver case label to its description
 *  @param solverConfigurations solver case label to the configuration properties read
 *  from the first solver instance the case created — the configuration that actually
 *  ran, not what was assumed
 *  @param traces cell label to the cell's iteration trace, for this pass's cells; empty unless
 *  the experiment captured traces and retains results
 *  @param wasStopped true when a stop ended the run before every problem was recorded; the
 *  problem results then cover the problems this pass recorded, and a result sink's record of
 *  the experiment stays unfinished so the next run resumes it
 */
data class BenchmarkSummary(
    val experimentName: String,
    val macroReplications: Int,
    val replicationBudgetPerRun: Int,
    val confirmation: ConfirmationOptions?,
    val verificationReplications: Int?,
    val startTime: Instant,
    val endTime: Instant,
    val problemResults: List<ProblemBenchmarkResult>,
    val solverCaseDescriptions: Map<String, String>,
    val solverConfigurations: Map<String, Map<String, String>>,
    val traces: Map<String, List<IterationTracePoint>>,
    val wasStopped: Boolean = false
) {
    /** All cell-level run records across all problems, in deterministic order. */
    val allRuns: List<BenchmarkRunResult>
        get() = problemResults.flatMap { it.runs }
}

package ksl.simopt.benchmark

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlin.time.Instant
import ksl.simopt.evaluator.EvaluationRequest
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.ModelInputs
import ksl.simopt.evaluator.FeasibilityFirstComparator
import ksl.simopt.evaluator.Solution
import ksl.simopt.evaluator.SubStreamsExhaustedException
import ksl.simopt.problem.InputMap
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.ReplicationBudgetStoppingCriterion
import ksl.simopt.solvers.SolutionQualityEvaluatorIfc
import ksl.simopt.solvers.Solver
import ksl.simopt.solvers.SolverResult
import ksl.simopt.solvers.concurrent.SubstreamUsage
import ksl.simopt.solvers.concurrent.ConcurrentSolverRunner
import ksl.simopt.solvers.concurrent.ConfirmationOptions
import ksl.simopt.solvers.concurrent.ConfirmationOutcome
import ksl.simopt.solvers.concurrent.MemberListenerIfc
import ksl.simopt.solvers.concurrent.MemberStatus
import ksl.simopt.solvers.concurrent.SolutionConfirmation
import ksl.simopt.solvers.concurrent.SolverFactoryIfc
import ksl.simopt.solvers.concurrent.SolverMemberResult
import ksl.simopt.solvers.concurrent.MemberEvaluatorFactoryIfc
import ksl.simopt.solvers.concurrent.SolverMemberTask
import ksl.utilities.random.rng.RNStreamProvider
import ksl.utilities.random.rng.RNStreamProviderIfc
import kotlinx.coroutines.CoroutineDispatcher
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 *  The benchmark grid: problems × solver configurations × macro-replications, run under
 *  the experiment-level fairness policies and concurrent execution, producing a
 *  [BenchmarkSummary] of cell-level run records, per-problem confirmation outcomes, and
 *  optimality gaps.
 *
 *  Fairness and reproducibility policies:
 *
 *  1. **Equal replication budgets.** Every cell's solver is wrapped to receive a
 *     replication-budget stopping criterion for [replicationBudgetPerRun] and an
 *     iteration ceiling equal to the budget (every iteration requests at least one
 *     replication, so the budget itself is a generous ceiling). The criterion is checked
 *     between iterations, so batch solvers can overshoot by up to one generation; the
 *     run record captures the actual consumption for normalization. If a case's factory
 *     installed its own solution-quality criterion, the wrap composes them (either
 *     stops the solver); the solver-internal convergence fallbacks that live behind the
 *     criterion slot are superseded, which is the intended equal-effort semantics.
 *  2. **Common starting points.** For each (problem, macro-replication), one starting
 *     point is pre-drawn on the launching thread and shared by every solver case —
 *     solvers race from common starts and macro-reps vary the start. Each cell receives
 *     its own copy. Population-based solvers that ignore starting points simply ignore
 *     them. The draw is addressed **absolutely** by (problem position, macro-replication):
 *     the problem at position p draws from stream p + 1 of the experiment's provider, and
 *     macro-replication r takes sub-stream r - 1 of it. A starting point therefore does not
 *     depend on how many draws preceded it, which is what makes [macroReplicationRange]
 *     compose and makes a repeated run reproduce. Widening a study's macro-replications, or
 *     appending a problem, leaves every existing draw where it was; inserting a problem
 *     shifts the positions after it, and with them their streams.
 *  3. **Confirmation (optional).** After all of a problem's cells complete, the best
 *     solutions are re-evaluated under common random numbers via a dedicated evaluator
 *     (provisioned as an extra member, so it has its own stream block) and the winner is
 *     picked from the confirmed estimates.
 *  4. **Determinism.** Cell identity, starting points, member stream blocks, and
 *     solver-side streams are all fixed at launch time, and results are consumed in cell
 *     order — for a fixed experiment configuration the summary does not depend on the
 *     worker count or thread timing (the concurrent substrate's guarantee, inherited).
 *
 *  Gap recording: when a problem has a [ReferenceSolution], every run's gap is computed
 *  against it (gap type from the reference); otherwise runs are gapped against the best
 *  objective found across the problem's valid runs (gap type BEST_FOUND). Gaps are
 *  oriented so that larger is worse regardless of the problem's optimization type.
 *
 *  Problems run sequentially; the cells of each problem run concurrently on at most
 *  [numWorkers] workers.
 *
 *  @param name the experiment's name; flows into every run record
 *  @param problems the problem cases; names must be unique
 *  @param solverCases the solver configurations; labels must be unique
 *  @param macroReplications the number of macro-replications per (problem, solver) pair
 *  in the study this experiment belongs to; it fixes the addressing of starting points,
 *  so blocks of one study must all declare the same value
 *  @param macroReplicationRange which of those macro-replications THIS experiment runs.
 *  Defaults to all of them. Running a study as several experiments over disjoint
 *  sub-ranges is cell-for-cell identical to running it as one, which is how a long study
 *  is checkpointed: each block is saved on completion and a resumed run skips the blocks
 *  already present
 *  @param replicationBudgetPerRun the per-cell replication budget
 *  @param confirmation confirmation-stage options; null disables confirmation
 *  @param captureIterationTraces when true, every cell solver's per-iteration progress
 *  (iteration, cumulative replications, best penalized objective) is captured into the
 *  summary's traces, keyed by cell label — opt-in because traces grow with the budget
 *  @param captureSolverState when true, each captured trace point also carries the cell
 *  solver's algorithm-specific state for that iteration. Gated separately from
 *  `captureIterationTraces` because the volume is an order of magnitude larger: a solver
 *  publishing six state values turns a study's trace rows into millions of state rows.
 *  Requires `captureIterationTraces`, since solver state rides on trace points.
 *  @param verificationReplications when non-null, each problem's winning point is
 *  re-simulated at this replication count on a dedicated evaluator and recorded — the
 *  classic verify-at-elevated-replications step
 *  @param numWorkers the maximum number of cells running at the same time; null uses
 *  the smaller of the cell count and the available processors
 *  @param experimentStreamProvider the stream provider for experiment-level draws
 *  (currently: the common starting points); defaults to a fresh provider so identically
 *  configured experiments reproduce each other exactly
 *  @param resultSink when supplied, receives each problem's result as it completes rather
 *  than only at the end, so a long study is checkpointed per problem instead of holding
 *  everything in heap and writing once. A sink also enables resume: a run attaches to an
 *  unfinished record of the same name and skips the problems already in it. A record stays
 *  unfinished when a run is stopped or fails. The summary `run()` returns covers only the
 *  problems that pass ran; the skipped ones are in the sink, not in the returned value.
 *  @param cellSolverDecorator invoked with each freshly created cell solver before it
 *  runs, on the cell's worker thread — the attachment hook for per-cell trackers and
 *  instrumentation; anything it touches must be safe to use from worker threads
 *  @param progressListener hears the run, each problem and each cell start and finish; null
 *  for none. See `BenchmarkProgressListenerIfc` for the threads its events come on.
 *  @param retainResults when false, the summary `run()` returns holds no problem results and
 *  no traces, and each problem's results and traces are dropped once the sink has them, so a
 *  study larger than the heap can run. False requires a [resultSink]; `canOmitResults` in the
 *  companion is its check.
 *  @param dispatcher the dispatcher every problem's cells run on, limited to [numWorkers]
 *  cells at a time; null gives each problem a pool of its own, as an I/O dispatcher limited
 *  to the worker count. A server can give every study slices of one dispatcher this way.
 *  `run()` blocks its calling thread while cells run, so it must not itself be called on a
 *  thread of that dispatcher: studies waiting there would hold the threads their cells need.
 */
class BenchmarkExperiment(
    val name: String,
    val problems: List<ProblemCase>,
    val solverCases: List<SolverCase>,
    val macroReplications: Int,
    val macroReplicationRange: IntRange = 1..macroReplications,
    val replicationBudgetPerRun: Int,
    val confirmation: ConfirmationOptions? = ConfirmationOptions(),
    val captureIterationTraces: Boolean = false,
    val captureSolverState: Boolean = false,
    val verificationReplications: Int? = null,
    val numWorkers: Int? = null,
    val resultSink: BenchmarkResultSink? = null,
    experimentStreamProvider: RNStreamProviderIfc = RNStreamProvider(),
    private val cellSolverDecorator: ((solver: Solver, problemName: String, solverLabel: String, repNum: Int) -> Unit)? = null,
    private val progressListener: BenchmarkProgressListenerIfc? = null,
    val retainResults: Boolean = true,
    private val dispatcher: CoroutineDispatcher? = null
) {

    init {
        val refusals = configurationProblems(
            name, problems, solverCases, macroReplications, macroReplicationRange, replicationBudgetPerRun,
            verificationReplications, numWorkers, captureIterationTraces, captureSolverState, resultSink, retainResults
        )
        require(refusals.isEmpty()) { refusals.joinToString(" ") }
    }

    /** True while [run] is executing; `run()` refuses to start again until it returns. */
    val isRunning: Boolean
        get() = myRunning.get()

    /** True from a call to [stop] until the run it stopped returns. */
    val isStopRequested: Boolean
        get() = myStopRequested.get()

    private val myRunning = AtomicBoolean(false)
    private val myStopRequested = AtomicBoolean(false)

    @Volatile
    private var myStopMessage: String? = null

    /** The runner of the problem whose cells are running, so a stop can reach them; null between problems. */
    @Volatile
    private var myCurrentRunner: ConcurrentSolverRunner? = null

    /**
     *  Asks the run in progress, or the next run, to stop. The run stops the cells of the problem
     *  running (each running cell ends after its current iteration, and cells not yet started do
     *  not start), waits for them, records nothing of that problem and runs no later one. It leaves
     *  the result sink's record unfinished, so the next `run()` of this experiment resumes from the
     *  interrupted problem, and returns a summary of the problems it recorded, with `wasStopped`
     *  true. A stop during a problem's confirmation or verification lets that stage finish, then
     *  does the same: the problem is not recorded. A stop made before `run()` is kept, and that run returns at once having done nothing.
     *  A stop arriving after the last problem was recorded changes nothing.
     *
     *  Safe to call from any thread, including a cell's worker thread; repeated calls do nothing
     *  more.
     *
     *  @param msg an optional message saying why the study is stopping, passed to the cells' solvers
     */
    @JvmOverloads
    fun stop(msg: String? = null) {
        if (myStopRequested.compareAndSet(false, true)) {
            myStopMessage = msg
            logger.info { "Benchmark experiment '$name': stop requested${msg?.let { " ($it)" } ?: ""}" }
        }
        val runner = myCurrentRunner
        // read again after the runner: a stop whose run ended meanwhile (and cleared the flag) must not
        // reach the runner of the next run
        if (myStopRequested.get()) runner?.requestStop(myStopMessage)
    }

    /** Calls the progress listener, if any; a listener that throws is logged and the study goes on. */
    private inline fun notifyProgress(event: String, call: BenchmarkProgressListenerIfc.() -> Unit) {
        val listener = progressListener ?: return
        try {
            listener.call()
        } catch (e: Exception) {
            logger.warn(e) { "Benchmark experiment '$name': the progress listener threw from $event; the study goes on" }
        }
    }

    /** The cells of this pass that ran to an end; counted on worker threads. */
    private val myCompletedCells = AtomicInteger(0)

    private val myExperimentStreamProvider: RNStreamProviderIfc = experimentStreamProvider

    /** The macro-replications this experiment runs, in order. */
    private val myRepNumbers: List<Int> = macroReplicationRange.toList()
    private val myTraces = java.util.concurrent.ConcurrentHashMap<String, MutableList<IterationTracePoint>>()
    private val mySolverConfigurations = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    /**
     *  Runs the full grid: for each problem (in order), launches all of its cells
     *  concurrently, awaits them in cell order, runs the optional confirmation stage,
     *  computes gaps, and records everything.
     *
     *  Repeatable: starting points are addressed absolutely by (problem, macro-replication)
     *  rather than drawn in sequence, so a second call reproduces the first. Each call's summary
     *  covers only that call's pass: the traces of an earlier call are cleared first, and the
     *  problems a sink already holds for an unfinished run are skipped. A [stop] ends the run
     *  early, as its KDoc says. When a run ends by throwing (an interrupt, a failing sink), its
     *  running cells are stopped and waited for first, and the sink's record stays unfinished.
     *
     *  @throws IllegalStateException when this experiment is already running; [isRunning] is the
     *  check
     */
    fun run(): BenchmarkSummary {
        check(myRunning.compareAndSet(false, true)) {
            "Benchmark experiment '$name' is already running; run() cannot start until the running call returns"
        }
        try {
            return runPass()
        } finally {
            myCurrentRunner = null
            myStopMessage = null
            myStopRequested.set(false)
            myRunning.set(false)
        }
    }

    private fun runPass(): BenchmarkSummary {
        val startTime = Clock.System.now()
        myTraces.clear()
        myCompletedCells.set(0)
        if (myStopRequested.get()) {
            logger.info { "Benchmark experiment '$name': stopped before it began" }
            return summary(startTime, emptyList(), wasStopped = true)
        }
        logger.info { "Benchmark experiment '$name': ${problems.size} problems x ${solverCases.size} solver cases x macro-replications $macroReplicationRange of $macroReplications, budget $replicationBudgetPerRun" }
        // A problem is skipped only because a sink says it is already recorded under an unfinished
        // experiment of this name. With no sink the set is empty and nothing is ever skipped.
        val alreadyDone = resultSink?.completedProblems(name) ?: emptySet()
        if (alreadyDone.isNotEmpty()) {
            logger.info { "Benchmark experiment '$name': resuming, skipping ${alreadyDone.size} already-recorded problems $alreadyDone" }
        }
        val cellsPerProblem = solverCases.size * myRepNumbers.size
        val skipped = problems.map { it.name }.filter { it in alreadyDone }.toSet()
        notifyProgress("runStarted") {
            runStarted(name, (problems.size - skipped.size) * cellsPerProblem, skipped)
        }
        val expId = resultSink?.beginExperiment(summaryHeader(startTime), resume = true)
        val problemResults = mutableListOf<ProblemBenchmarkResult>()
        var wasStopped = false
        for ((problemIndex, problemCase) in problems.withIndex()) {
            if (problemCase.name in alreadyDone) {
                continue
            }
            if (myStopRequested.get()) {
                wasStopped = true
                break
            }
            notifyProgress("problemStarted") { problemStarted(problemCase.name, cellsPerProblem) }
            // The problem's index within the full problem list, not within this pass, so a resumed
            // run addresses starting points exactly as an uninterrupted one does.
            val result = runProblem(problemIndex, problemCase)
            if (result == null) {
                // a stop interrupted the problem: nothing of it is recorded, its traces included, and a
                // resumed run redoes it
                myTraces.keys.removeAll(cellLabels(problemCase).toSet())
                notifyProgress("problemFinished") { problemFinished(problemCase.name, false) }
                wasStopped = true
                break
            }
            val cellLabels = result.runs.map { it.cellLabel }.toSet()
            if (resultSink != null && expId != null) {
                resultSink.problemCompleted(
                    expId,
                    result,
                    myTraces.filterKeys { it in cellLabels }.mapValues { (_, points) -> points.toList() }
                )
            }
            if (retainResults) {
                problemResults.add(result)
            } else {
                // the sink has the problem; holding it here too is what retainResults = false avoids
                myTraces.keys.removeAll(cellLabels)
            }
            notifyProgress("problemFinished") { problemFinished(problemCase.name, true) }
        }
        val endTime = Clock.System.now()
        if (!wasStopped && resultSink != null && expId != null) {
            resultSink.endExperiment(expId, endTime, mySolverConfigurations.toMap())
        }
        logger.info { "Benchmark experiment '$name' ${if (wasStopped) "stopped" else "complete"}" }
        notifyProgress("runFinished") { runFinished(name, myCompletedCells.get(), wasStopped) }
        return summary(startTime, problemResults, wasStopped, endTime)
    }

    private fun summary(
        startTime: Instant,
        problemResults: List<ProblemBenchmarkResult>,
        wasStopped: Boolean,
        endTime: Instant = Clock.System.now()
    ) = BenchmarkSummary(
        experimentName = name,
        macroReplications = myRepNumbers.size,
        replicationBudgetPerRun = replicationBudgetPerRun,
        confirmation = confirmation,
        verificationReplications = verificationReplications,
        startTime = startTime,
        endTime = endTime,
        problemResults = problemResults,
        solverCaseDescriptions = solverCases.associate { it.label to it.description },
        solverConfigurations = mySolverConfigurations.toMap(),
        traces = if (retainResults) myTraces.mapValues { (_, points) -> points.toList() } else emptyMap(),
        wasStopped = wasStopped
    )

    /** What a sink needs before the first problem runs. */
    private fun summaryHeader(startTime: Instant): BenchmarkSummaryHeader = BenchmarkSummaryHeader(
        experimentName = name,
        macroReplications = myRepNumbers.size,
        replicationBudgetPerRun = replicationBudgetPerRun,
        confirmationTopK = confirmation?.topK,
        confirmationReplications = confirmation?.replicationsPerCandidate,
        verificationReplications = verificationReplications,
        // The experiment's problem count, not this pass's, so a resumed run does not shrink the
        // record of how big the study was.
        numProblems = problems.size,
        solverCaseDescriptions = solverCases.associate { it.label to it.description },
        startTime = startTime,
        tracesCaptured = captureIterationTraces,
        solverStateCaptured = captureSolverState,
        kslVersion = kslVersion
    )

    /**
     *  The KSL version this experiment runs on, passed to the result sink so that a streamed, and
     *  therefore resumable, experiment records it. Null records no version. A resumed experiment
     *  keeps the version recorded when it started.
     */
    var kslVersion: String? = null

    /**
     *  The overall confidence at which a cell's best point is assessed against the problem's
     *  response constraints. Taken from the confirmation options so the per-constraint record and
     *  the confirmation's own selection read feasibility at the same level; 0.99 when confirmation
     *  is disabled, which is what both `ConfirmationOptions` and `Solver.recommendationCILevel`
     *  default to.
     */
    private val assessmentCILevel: Double
        get() = confirmation?.recommendationCILevel ?: 0.99

    /** The label of the cell running [solverCase] on [problemCase] in macro-replication [repNum]. */
    private fun cellLabel(problemCase: ProblemCase, solverCase: SolverCase, repNum: Int): String =
        "${problemCase.name}_${solverCase.label}_r$repNum"

    /** The labels of every cell of [problemCase] this experiment runs. */
    private fun cellLabels(problemCase: ProblemCase): List<String> =
        solverCases.flatMap { solverCase -> myRepNumbers.map { cellLabel(problemCase, solverCase, it) } }

    /**
     *  Runs one problem's cells, then its confirmation and verification, and returns its result;
     *  null when a stop arrived before the result was complete (during the cells, the confirmation
     *  or the verification), so that nothing of it is recorded.
     */
    private fun runProblem(problemIndex: Int, problemCase: ProblemCase): ProblemBenchmarkResult? {
        logger.info { "Benchmark '$name': running problem '${problemCase.name}'" }
        val problemDefinition = problemCase.problemDefinitionFactory()
        // A member's stream block is derived from the index it is created with, and the runner
        // numbers members by their position in ITS task list -- which shrinks when only part of
        // the study runs. Remap those positions onto study-wide member numbers so that a cell's
        // streams depend on (solver, macro-replication) rather than on which block it ran in.
        // For the full range this mapping is the identity, so an unblocked run is unchanged.
        val evaluatorFactory = StudyIndexedEvaluatorFactory(
            problemCase.evaluatorFactoryProvider(problemDefinition),
            ::studyMemberIndex,
            // every cell of the study, and the confirmation and verification evaluator after them
            solverCases.size * macroReplications + 1
        )
        // One common starting point per macro-replication, pre-drawn on this thread and
        // addressed absolutely: this problem draws from its own stream, and macro-replication
        // r sits on sub-stream r - 1 of it. The point for (problem, r) therefore depends only
        // on (problem, r) -- not on how many problems or replications came before -- so
        // disjoint macroReplicationRange blocks reproduce the same points a whole run would
        // give, and adding a problem does not perturb any other problem's starts.
        val startingPointStream = myExperimentStreamProvider.rnStream(problemIndex + 1)
        val startingPoints: Map<Int, InputMap> = myRepNumbers.associateWith { repNum ->
            startingPointStream.resetStartStream()
            startingPointStream.advanceSubStreams((repNum - 1).toLong())
            problemDefinition.startingPoint(startingPointStream)
        }
        // cells in deterministic order: solver case major, macro-replication minor
        val tasks = mutableListOf<SolverMemberTask>()
        for (solverCase in solverCases) {
            for (repNum in myRepNumbers) {
                val cellLabel = cellLabel(problemCase, solverCase, repNum)
                tasks.add(
                    SolverMemberTask(
                        solverFactory = budgeted(problemDefinition, solverCase),
                        label = cellLabel,
                        // a private copy: starting points are shared across cells by value
                        startingPoint = problemDefinition.toInputMap(startingPoints.getValue(repNum).toMutableMap()),
                        innerSolverDecorator = cellSolverDecorator?.let { decorator ->
                            { solver, _ -> decorator(solver, problemCase.name, solverCase.label, repNum) }
                        }
                    )
                )
            }
        }
        val cellListener = object : MemberListenerIfc {
            override fun memberStarted(memberIndex: Int, label: String) {
                notifyProgress("cellStarted") { cellStarted(problemCase.name, label) }
            }

            override fun memberFinished(memberIndex: Int, label: String, status: MemberStatus) {
                if (status != MemberStatus.STOPPED_BEFORE_START) myCompletedCells.incrementAndGet()
                notifyProgress("cellFinished") { cellFinished(problemCase.name, label, status) }
            }
        }
        val runner = ConcurrentSolverRunner(
            problemDefinition, tasks, evaluatorFactory, numWorkers, dispatcher,
            if (progressListener != null) cellListener else null
        )
        // published before the stop flag is read, so a stop either sees this runner or is seen here
        myCurrentRunner = runner
        if (myStopRequested.get()) runner.requestStop(myStopMessage)
        val memberResults: List<SolverMemberResult>
        try {
            runner.launchAll()
            memberResults = tasks.indices.map { runner.awaitMember(it) }
        } catch (e: Throwable) {
            // an interrupt, or a failure while awaiting: the cells still running on worker threads
            // are stopped and waited for, so none outlives the call
            runner.stopAwaitAndShutdown("Benchmark experiment '$name' ended by ${e::class.simpleName}")
            throw e
        } finally {
            myCurrentRunner = null
        }
        runner.shutdown()
        if (myStopRequested.get()) {
            logger.info { "Benchmark '$name': problem '${problemCase.name}' was stopped and is not recorded" }
            return null
        }
        // Every member has been released by now, so its consumption is known.
        val substreamUsage = tasks.indices.map { evaluatorFactory.substreamUsage(it) }
        // confirmation and verification share a dedicated evaluator, provisioned as an
        // extra member index so it gets its own stream block
        var confirmationOutcome: ConfirmationOutcome? = null
        var verification: Solution? = null
        val candidates = memberResults.filter { it.isSuccess && it.recommendedSolution.isValid }.map { it.recommendedSolution }
        if (candidates.isNotEmpty() && (confirmation != null || verificationReplications != null)) {
            val extraEvaluator = evaluatorFactory.createEvaluator(CONFIRMATION_MEMBER)
            try {
                if (confirmation != null) {
                    confirmationOutcome = skippedIfSubStreamsRunOut("confirmation", problemCase.name) {
                        SolutionConfirmation.confirmBest(
                            candidates, extraEvaluator, problemDefinition, confirmation
                        )
                    }
                }
                if (verificationReplications != null) {
                    // With confirmation disabled the winner to verify is chosen here instead.
                    // Use the same feasibility-first rule confirmation and Solver.bestSolution use,
                    // so every path that names a reported answer names it the same way.
                    val winningPoint = confirmationOutcome?.winner
                        ?: candidates.minWithOrNull(FeasibilityFirstComparator())
                    if (winningPoint != null) {
                        val modelInputs = ModelInputs(
                            modelIdentifier = problemDefinition.modelIdentifier,
                            numReplications = verificationReplications,
                            inputs = winningPoint.inputMap,
                            responseNames = problemDefinition.allResponseNames.toSet()
                        )
                        val request = EvaluationRequest(
                            modelIdentifier = problemDefinition.modelIdentifier,
                            modelInputs = listOf(modelInputs),
                            cachingAllowed = false
                        )
                        verification = skippedIfSubStreamsRunOut("verification", problemCase.name) {
                            extraEvaluator.evaluate(request).values.firstOrNull()
                        }
                    }
                }
            } finally {
                evaluatorFactory.release(CONFIRMATION_MEMBER, extraEvaluator, true)
            }
        }
        if (myStopRequested.get()) {
            // a stop during confirmation or verification: the problem is not recorded either
            logger.info { "Benchmark '$name': problem '${problemCase.name}' was stopped and is not recorded" }
            return null
        }
        return recordProblem(
            problemCase, problemDefinition, startingPoints, memberResults,
            confirmationOutcome, verification, substreamUsage
        )
    }

    /**
     *  Binds a case's factory to the problem and wraps it so every created solver
     *  receives the experiment's budget criterion (composed with any criterion the case
     *  installed) and an iteration ceiling equal to the budget. The wrap also captures
     *  the case's actually-running configuration (once, from the first instance) and
     *  attaches the iteration-trace listener when trace capture is on.
     */
    private fun budgeted(
        problemDefinition: ProblemDefinition,
        solverCase: SolverCase
    ): SolverFactoryIfc {
        val budgetCriterion = ReplicationBudgetStoppingCriterion(replicationBudgetPerRun)
        return SolverFactoryIfc { evaluator, memberIndex, solverName ->
            val solver = solverCase.solverFactory.create(problemDefinition, evaluator, memberIndex, solverName)
            solver.maximumNumberIterations = replicationBudgetPerRun
            val caseCriterion = solver.solutionQualityEvaluator
            solver.solutionQualityEvaluator = if (caseCriterion == null) {
                budgetCriterion
            } else {
                SolutionQualityEvaluatorIfc { s ->
                    budgetCriterion.isStoppingCriteriaReached(s) || caseCriterion.isStoppingCriteriaReached(s)
                }
            }
            mySolverConfigurations.putIfAbsent(solverCase.label, solver.configurationProperties.toMap())
            if (captureIterationTraces) {
                // the cell's worker owns the list; the map is concurrent because cells
                // are created on different workers
                val tracePoints = mutableListOf<IterationTracePoint>()
                myTraces[solverName] = tracePoints
                solver.snapShotFrequency = 1
                solver.iterationEmitter.attach { snapshot ->
                    tracePoints.add(
                        IterationTracePoint(
                            iteration = snapshot.iterationNumber,
                            cumulativeReplications = snapshot.numReplicationsRequested,
                            bestPenalizedObjective = snapshot.penalizedObjFncValue,
                            solverState = if (captureSolverState) {
                                snapshot.solverSpecificState ?: emptyMap()
                            } else {
                                emptyMap()
                            }
                        )
                    )
                }
            }
            solver
        }
    }

    /**
     *  The study-wide member number for a task at [taskIndex] in this experiment's task list.
     *  Tasks are ordered solver-case major, macro-replication minor, so the study-wide number is
     *  the position the same cell would occupy if the whole study ran as one experiment.
     */
    private fun studyMemberIndex(taskIndex: Int): Int {
        if (taskIndex == CONFIRMATION_MEMBER) {
            // one past the last study member, so it never collides with a cell
            return solverCases.size * macroReplications
        }
        val solverIndex = taskIndex / myRepNumbers.size
        val repNum = myRepNumbers[taskIndex % myRepNumbers.size]
        return solverIndex * macroReplications + (repNum - 1)
    }

    /**
     *  Runs [block], the confirmation or verification of a problem, and returns its result; null,
     *  so that the problem is recorded without it, when it found no sub-streams left: a single run
     *  larger than the problem's sub-stream block.
     */
    private fun <R> skippedIfSubStreamsRunOut(what: String, problemName: String, block: () -> R): R? {
        return try {
            block()
        } catch (e: SubStreamsExhaustedException) {
            logger.warn {
                "Problem $problemName is recorded without its $what: ${e.message} Increase the problem's substreamBlockSize."
            }
            null
        }
    }

    /**
     *  Presents a member-evaluator factory under study-wide member numbering. See
     *  [studyMemberIndex]; the sentinel [CONFIRMATION_MEMBER] addresses the confirmation and
     *  verification evaluator.
     */
    private class StudyIndexedEvaluatorFactory(
        private val inner: MemberEvaluatorFactoryIfc,
        private val studyIndexOf: (Int) -> Int,
        private val studyMemberCount: Int
    ) : MemberEvaluatorFactoryIfc {
        override fun createEvaluator(memberIndex: Int): EvaluatorIfc =
            inner.createEvaluator(studyIndexOf(memberIndex))

        override fun release(memberIndex: Int, evaluator: EvaluatorIfc, reusable: Boolean) =
            inner.release(studyIndexOf(memberIndex), evaluator, reusable)

        override fun substreamUsage(memberIndex: Int): SubstreamUsage? =
            inner.substreamUsage(studyIndexOf(memberIndex))

        /** Lays out blocks for the whole study, whatever part of it this runner runs. */
        override fun reserveBlocks(memberCount: Int) = inner.reserveBlocks(studyMemberCount)
    }

    private fun recordProblem(
        problemCase: ProblemCase,
        problemDefinition: ProblemDefinition,
        startingPoints: Map<Int, InputMap>,
        memberResults: List<SolverMemberResult>,
        confirmationOutcome: ConfirmationOutcome?,
        verification: Solution?,
        substreamUsage: List<SubstreamUsage?>
    ): ProblemBenchmarkResult {
        // orient objectives so that smaller is always better for basis/gap computations
        val orientation = problemDefinition.objFncFactor
        val reference = problemCase.referenceSolution
        val validBests = memberResults.filter { it.isSuccess && it.recommendedSolution.isValid }
        val gapBasis: Double?
        val gapType: GapType?
        if (reference != null) {
            gapBasis = reference.objectiveValue
            gapType = when (reference.type) {
                ReferenceType.KNOWN_OPTIMUM -> GapType.KNOWN_OPTIMUM
                ReferenceType.BEST_KNOWN -> GapType.BEST_KNOWN
            }
        } else {
            gapBasis = validBests.minOfOrNull { orientation * it.recommendedSolution.average }
                ?.let { it * orientation }
            gapType = if (gapBasis != null) GapType.BEST_FOUND else null
        }
        val runs = memberResults.mapIndexed { cellIndex, member ->
            val solverCase = solverCases[cellIndex / myRepNumbers.size]
            val repNum = myRepNumbers[cellIndex % myRepNumbers.size]
            // the answer the cell's solver recommends: for ISC its clean-up winner, not its lowest point estimate
            val best = member.recommendedSolution
            val isBestValid = member.isSuccess && best.isValid
            val completed = member.solverResult as? SolverResult.Completed
            val gap = if (isBestValid && gapBasis != null) {
                orientation * (best.average - gapBasis)
            } else {
                null
            }
            BenchmarkRunResult(
                experimentName = name,
                problemName = problemCase.name,
                solverLabel = solverCase.label,
                repNum = repNum,
                cellLabel = member.label,
                status = member.status,
                startingPoint = startingPoints.getValue(repNum).toMap(),
                bestInputs = best.inputMap.toMap(),
                bestObjective = best.average,
                bestPenalizedObjective = best.recordedPenalizedObjFncValue,
                isBestValid = isBestValid,
                isInputFeasible = best.isInputFeasible(),
                responseConstraintViolation = best.responseConstraintViolationPenalty,
                responseEstimates = best.responseEstimatesMap + (best.estimatedObjFnc.name to best.estimatedObjFnc),
                responseConstraintAssessments = best.responseConstraintAssessments(assessmentCILevel).values.toList(),
                numOracleCalls = member.numOracleCalls,
                numReplicationsRequested = member.numReplicationsRequested,
                totalIterations = completed?.totalIterations,
                wallClockMillis = completed?.executionTimeMillis,
                cpuTimeMillis = member.cpuTimeMillis,
                gap = gap,
                gapType = if (gap != null) gapType else null,
                errorMessage = member.error?.message,
                substreamsConsumed = substreamUsage[cellIndex]?.consumed,
                substreamBlockSize = substreamUsage[cellIndex]?.blockSize,
                substreamsExhausted = substreamUsage[cellIndex]?.exhausted
            )
        }
        // With confirmation disabled this is where the REPORTED winner is chosen. The members it
        // chooses between each already carry the answer its solver recommends; select among
        // them by the same rule rather than by the penalized objective, whose multiplier is
        // iteration-relative and so is not comparable between members that finished at different
        // times. See SolutionConfirmation.confirmBest for the same rule on the confirmation path.
        val recommendationComparator = FeasibilityFirstComparator()
        val winner = confirmationOutcome?.winner
            ?: validBests.map { it.recommendedSolution }.minWithOrNull(recommendationComparator)
        return ProblemBenchmarkResult(
            problemName = problemCase.name,
            tags = problemCase.tags,
            dimension = problemDefinition.inputSize,
            optimizationType = problemDefinition.optimizationType,
            numResponseConstraints = problemDefinition.responseConstraints.size,
            responseConstraints = problemDefinition.responseConstraints,
            runs = runs,
            confirmation = confirmationOutcome,
            winner = winner,
            verification = verification,
            gapBasisObjective = gapBasis,
            gapType = gapType
        )
    }

    companion object {
        /**
         *  Addresses the dedicated confirmation and verification evaluator rather than a cell.
         *  Negative so it can never be a task-list position.
         */
        private const val CONFIRMATION_MEMBER: Int = -1

        val logger: KLogger = KotlinLogging.logger {}

        /**
         *  Whether an experiment may omit its results from the summary (`retainResults` false):
         *  only with a result sink, which then holds them.
         *
         *  @param resultSink the sink the experiment would be given, or null
         *  @return true when [resultSink] is given
         */
        @JvmStatic
        fun canOmitResults(resultSink: BenchmarkResultSink?): Boolean = resultSink != null

        /**
         *  Every refusal the constructor would make for these values, each a message naming the
         *  value at fault; empty when the constructor accepts them. The constructor calls this and
         *  throws an `IllegalArgumentException` with the messages joined, so an application can check
         *  a document's experiment section without constructing an experiment. The parameters are
         *  the constructor's, with the same meanings.
         *
         *  @return the refusals, in the order of the parameters they concern
         */
        @JvmStatic
        @JvmOverloads
        fun configurationProblems(
            name: String,
            problems: List<ProblemCase>,
            solverCases: List<SolverCase>,
            macroReplications: Int,
            macroReplicationRange: IntRange = 1..macroReplications,
            replicationBudgetPerRun: Int,
            verificationReplications: Int? = null,
            numWorkers: Int? = null,
            captureIterationTraces: Boolean = false,
            captureSolverState: Boolean = false,
            resultSink: BenchmarkResultSink? = null,
            retainResults: Boolean = true
        ): List<String> {
            val refusals = mutableListOf<String>()
            if (name.isBlank()) refusals.add("The experiment name must not be blank.")
            if (problems.isEmpty()) refusals.add("At least one problem case must be supplied.")
            val problemNames = problems.map { it.name }
            if (problemNames.toSet().size != problemNames.size) {
                val repeated = problemNames.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
                refusals.add("Problem case names must be unique; $repeated appear more than once in $problemNames.")
            }
            if (solverCases.isEmpty()) refusals.add("At least one solver case must be supplied.")
            val labels = solverCases.map { it.label }
            if (labels.toSet().size != labels.size) {
                val repeated = labels.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
                refusals.add("Solver case labels must be unique; $repeated appear more than once in $labels.")
            }
            if (macroReplications < 1) refusals.add("macroReplications must be >= 1; was $macroReplications.")
            if (macroReplications < 1) {
                // no range can lie within an empty study; the macroReplications refusal says why
            } else if (macroReplicationRange.isEmpty()) {
                refusals.add("macroReplicationRange must not be empty; was $macroReplicationRange.")
            } else if (macroReplicationRange.first < 1 || macroReplicationRange.last > macroReplications) {
                refusals.add("macroReplicationRange $macroReplicationRange must lie within 1..$macroReplications.")
            }
            if (replicationBudgetPerRun < 1) {
                refusals.add("replicationBudgetPerRun must be >= 1; was $replicationBudgetPerRun.")
            }
            if (verificationReplications != null && verificationReplications < 1) {
                refusals.add("verificationReplications must be >= 1 when specified; was $verificationReplications.")
            }
            if (numWorkers != null && numWorkers <= 0) {
                refusals.add("numWorkers must be > 0 when specified; was $numWorkers.")
            }
            // Solver state is carried on trace points, so asking for it without traces would record
            // nothing and say nothing about why. Refuse the combination rather than no-op quietly.
            if (captureSolverState && !captureIterationTraces) {
                refusals.add("captureSolverState requires captureIterationTraces; solver state is recorded on trace points.")
            }
            if (!retainResults && !canOmitResults(resultSink)) {
                refusals.add("retainResults = false requires a resultSink, which would then be the only place the results are kept.")
            }
            return refusals
        }
    }
}

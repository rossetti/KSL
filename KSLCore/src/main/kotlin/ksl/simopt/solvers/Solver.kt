package ksl.simopt.solvers

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import ksl.simopt.cache.MemorySolutionCache
import ksl.simopt.cache.SimulationRunCacheIfc
import ksl.simopt.cache.SolutionCacheIfc
import ksl.simopt.evaluator.*
import ksl.simopt.problem.InputMap
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.problem.ProblemDefinition.Companion.defaultMaximumFeasibleSamplingIterations
import ksl.simopt.solvers.FixedGrowthRateReplicationSchedule.Companion.defaultReplicationGrowthRate
import ksl.simopt.solvers.FixedGrowthRateReplicationSchedule.Companion.defaultMaxNumReplications
import ksl.simopt.solvers.algorithms.CENormalSampler
import ksl.simopt.solvers.algorithms.CESampler
import ksl.simopt.solvers.algorithms.CoolingScheduleIfc
import ksl.simopt.solvers.algorithms.CrossEntropySolver
import ksl.simopt.solvers.algorithms.ExponentialCoolingSchedule
import ksl.simopt.solvers.algorithms.RSplineSolver
import ksl.simopt.solvers.algorithms.RSplineSolver.Companion.defaultInitialSampleSize
import ksl.simopt.solvers.algorithms.RandomRestartSolver
import ksl.simopt.solvers.algorithms.RandomRestartSolver.Companion.defaultMaxRestarts
import ksl.simopt.solvers.algorithms.SimulatedAnnealing
import ksl.simopt.solvers.algorithms.SimulatedAnnealing.Companion.defaultInitialTemperature
import ksl.simopt.solvers.algorithms.StochasticHillClimber
import ksl.simopt.solvers.algorithms.genetic.BlendCrossover
import ksl.simopt.solvers.algorithms.genetic.CrossoverOperatorIfc
import ksl.simopt.solvers.algorithms.genetic.GaussianMutation
import ksl.simopt.solvers.algorithms.genetic.GeneticAlgorithmSolver
import ksl.simopt.solvers.algorithms.genetic.MutationOperatorIfc
import ksl.simopt.solvers.algorithms.genetic.SelectionOperatorIfc
import ksl.simopt.solvers.algorithms.genetic.TournamentSelection
import ksl.simopt.solvers.algorithms.pso.BoundaryHandlerIfc
import ksl.simopt.solvers.algorithms.pso.ClampToBounds
import ksl.simopt.solvers.algorithms.pso.InertiaWeightScheduleIfc
import ksl.simopt.solvers.algorithms.pso.LinearDecreasingInertia
import ksl.simopt.solvers.algorithms.pso.ParticleSwarmSolver
import ksl.simopt.solvers.algorithms.bo.AcquisitionFunctionIfc
import ksl.simopt.solvers.algorithms.bo.BayesianOptimizationSolver
import ksl.simopt.solvers.algorithms.bo.ExpectedImprovement
import ksl.simopt.solvers.algorithms.isc.ISCSolver
import ksl.simopt.solvers.algorithms.TemperatureConfiguration
import ksl.simopt.solvers.algorithms.freshCopy
import ksl.simopt.solvers.algorithms.canCopy
import ksl.simopt.solvers.algorithms.bo.AcquisitionOptimizerIfc
import ksl.simopt.solvers.algorithms.bo.BestPosteriorMeanIncumbent
import ksl.simopt.solvers.algorithms.bo.FixedHyperparameters
import ksl.simopt.solvers.algorithms.bo.GaussianProcessModel
import ksl.simopt.solvers.algorithms.bo.HyperparameterFitterIfc
import ksl.simopt.solvers.algorithms.bo.IncumbentRuleIfc
import ksl.simopt.solvers.algorithms.bo.InitialDesignIfc
import ksl.simopt.solvers.algorithms.bo.LatinHyperCubeDesign
import ksl.simopt.solvers.algorithms.bo.SampledAcquisitionOptimizer
import ksl.simopt.solvers.algorithms.bo.SurrogateModelIfc
import ksl.simopt.solvers.algorithms.isc.CleanUpProcedure
import ksl.simopt.solvers.algorithms.isc.CompassSolver
import ksl.simopt.solvers.algorithms.pso.VelocityInitializerIfc
import ksl.simopt.solvers.algorithms.pso.ZeroVelocity
import ksl.simopt.solvers.concurrent.ConcurrentRunOptions
import ksl.simopt.solvers.concurrent.MemberStreamProvider
import ksl.simopt.solvers.concurrent.PooledMemberEvaluatorFactory
import ksl.simopt.solvers.concurrent.SolverFactoryIfc
import ksl.simulation.ExperimentRunParametersIfc
import ksl.simulation.IterativeProcess
import ksl.simulation.IterativeProcessIfc
import ksl.simulation.IterativeProcessStatusIfc
import ksl.simulation.ModelBuilderIfc
import ksl.utilities.Identity
import ksl.utilities.Interval
import ksl.utilities.IdentityIfc
import ksl.utilities.observers.Emitter
import ksl.utilities.random.rng.RNStreamIfc
import ksl.utilities.random.rng.RNStreamProvider
import ksl.utilities.random.rng.RNStreamProviderIfc

enum class SolverStatus {
    INITIALIZED, // Emitted after state reset, right before iteration 0
    STARTED,     // Emitted right as the algorithmic while-loop begins
    COMPLETED,   // Emitted when the run finishes naturally
    ERROR        // Emitted if an unhandled exception breaks the loop
}

/**
 *  A promise to emit the solver's state
 */
interface IterationEmitterIfc {
    val iterationEmitter: Emitter<SolverStateSnapshot>
}

class IterationEmitter : IterationEmitterIfc {
    override val iterationEmitter: Emitter<SolverStateSnapshot> = Emitter()
}

interface LifeCycleEmitterIfc {
    val lifeCycleEmitter: Emitter<SolverStatus>
}

class LifeCycleEmitter : LifeCycleEmitterIfc {
    override val lifeCycleEmitter: Emitter<SolverStatus> = Emitter()
}

/**
 * An immutable representation of a solver's state at a specific point in time during the optimization process.
 * * This class is designed to be emitted or recorded at the end of algorithmic iterations (or macro-steps).
 * Because it is strictly an immutable snapshot, it can be safely stored in historical lists or passed
 * across threads without risking the "live reference" mutation problem.
 *
 * @param iterationNumber The current algorithmic iteration or step at which this snapshot was taken.
 * @param numOracleCalls The cumulative total number of times the simulation oracle has been invoked by the solver up to this point.
 * @param numReplicationsRequested The cumulative total number of individual simulation replications requested across all oracle calls up to this point.
 * @param bestSolutionSoFar The best [Solution] discovered by the solver up to this iteration.
 * @param estimatedObjFncValue The objective function value associated with the [bestSolutionSoFar].
 * @param penalizedObjFncValue The penalized objective function value associated with the [bestSolutionSoFar].
 * @param currentSolution The latest solution found. It may not be the best due to algorithm trajectories.
 * @param solverSpecificState An optional map containing algorithm-specific metrics that do not apply generally to all solvers
 * (e.g., `mapOf("temperature" to 50.0)` for Simulated Annealing, or `"splineCalls"` for R-SPLINE). Defaults to `null`.
 * @param recommendedSolution The solution the solver recommends at this point (see `Solver.recommendedSolution`): the
 * [bestSolutionSoFar], unless the solver has selected a winner by a further procedure, as ISC's clean-up does.
 * @param recommendedSolutionInterval A confidence interval on the recommended solution's objective when the solver's
 * procedure gives one, as ISC's clean-up does; otherwise null.
 */
data class SolverStateSnapshot(
    val iterationNumber: Int,
    val numOracleCalls: Int,
    val numReplicationsRequested: Int,
    val bestSolutionSoFar: Solution,
    val currentSolution: Solution,
    val estimatedObjFncValue: Double = bestSolutionSoFar.estimatedObjFncValue,
    val penalizedObjFncValue: Double = bestSolutionSoFar.recordedPenalizedObjFncValue,
    val solverSpecificState: Map<String, Double>? = null,
    val recommendedSolution: Solution = bestSolutionSoFar,
    val recommendedSolutionInterval: Interval? = null
)

/**
 *  A solver is an iterative algorithm that searches for the optimal solution to a defined problem.
 *  In this abstract base class, the algorithm is conceptualized as having a main iterative loop.
 *  The loop is the main loop that ultimately determines the convergence of the algorithm
 *  and recommended solution.  Some algorithms have "inner" loops". In general,
 *  inner loops are used to control localized search for solutions.  If an algorithm has additional inner loops,
 *  these can be embedded within the main loop via the subclassing process.
 *
 *  Specialized implementations may have specific methods for determining stopping criteria; however,
 *  to avoid the execution of a large number of iterations, the iterative process has a specified maximum
 *  number of iterations.
 *
 *  Within the context of simulation optimization, the supplied evaluator promises to execute requests
 *  for evaluations of the simulation model at particular design points (as determined by the algorithm).
 *  In addition, because of the stochastic nature of the evaluation, the solver may request one or more replications
 *  for its evaluation requests. The number of replications may dynamically change, and thus the user needs to
 *  supply a function to determine the number of replications per evaluation.  Within the framework of the
 *  hooks for subclasses, the user could specify more complex procedures for determining the number of replications per
 *  evaluation.
 *
 *  @param problemDefinition the problem being solved
 *  @param evaluator the reference to the evaluator for evaluating responses from the model
 *  @param maximumIterations the maximum number of iterations permitted for the main loop. This must be
 *  greater than 0.
 *  @param replicationsPerEvaluation the function controlling how many replications are requested for each evaluation
 *  @param name a name to help with identifying the solver when multiple solvers are used on a problem
 */
abstract class Solver(
    val problemDefinition: ProblemDefinition,
    evaluator: EvaluatorIfc,
    maximumIterations: Int,
    var replicationsPerEvaluation: ReplicationPerEvaluationIfc,
    name: String? = null
) : IdentityIfc by Identity(name), Comparator<Solution>, IterationEmitterIfc by IterationEmitter(),
    LifeCycleEmitterIfc by LifeCycleEmitter() {

    init {
        require(maximumIterations > 0) { "maximum number of iterations must be > 0" }
    }

    /**
     *  A solver is an iterative algorithm that searches for the optimal solution to a defined problem.
     *  In this abstract base class, the algorithm is conceptualized as having a main iterative loop.
     *  The loop is the main loop that ultimately determines the convergence of the algorithm
     *  and recommended solution.  Some algorithms have "inner" loops". In general,
     *  inner loops are used to control localized search for solutions.  If an algorithm has additional inner loops,
     *  these can be embedded within the main loop via the subclassing process.
     *
     *  Specialized implementations may have specific methods for determining stopping criteria; however,
     *  to avoid the execution of a large number of iterations, the iterative process has a specified maximum
     *  number of iterations.
     *
     *  Within the context of simulation optimization, the supplied evaluator promises to execute requests
     *  for evaluations of the simulation model at particular design points (as determined by the algorithm).
     *  In addition, because of the stochastic nature of the evaluation, the solver may request one or more replications
     *  for its evaluation requests. The number of replications may dynamically change, and thus the user needs to
     *  supply a function to determine the number of replications per evaluation.  Within the framework of the
     *  hooks for subclasses, the user could specify more complex procedures for determining the number of replications per
     *  evaluation.
     *
     *  @param maximumIterations the maximum number of iterations permitted for the main loop. This must be
     *  greater than 0.
     *  @param replicationsPerEvaluation a fixed number of replications for each evaluation
     *  @param name a name to help with identifying the solver when multiple solvers are used on a problem
     */
    constructor(
        problemDefinition: ProblemDefinition,
        evaluator: EvaluatorIfc,
        maximumIterations: Int,
        replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
        name: String? = null
    ) : this(
        problemDefinition,
        evaluator,
        maximumIterations,
        FixedReplicationsPerEvaluation(replicationsPerEvaluation),
        name
    )

    /**
     *  If a listener is attached to the solver via its iterationEmitter property,
     *  then snapshots of the solver's state are captured at the end of each iteration
     *  according to this specified frequency. For example, if the frequency is 10,
     *  then every 10th iteration is emitted. The default is 1.  If nothing listens
     *  for emissions, then no snapshots are emitted.
     */
    var snapShotFrequency: Int = 1
        set(value) {
            require(value > 0) { "snapshot frequency must be > 0" }
            field = value
        }

    /**
     *  The outer iterative process. See [IterativeProcess] for
     *  the iterative process pattern.
     */
    private val myMainIterativeProcess = MainIterativeProcess()

    /**
     *  Allow the status of the iterative process to be accessible
     */
    @Suppress("unused")
    val iterativeProcess: IterativeProcessStatusIfc
        get() = myMainIterativeProcess

    /**
     *  The evaluator used by the solver.
     */
    val evaluator: EvaluatorIfc = evaluator

    /**
     *  Permits capture of evaluated solutions locally by the solver.
     *  Not all solvers retain past solutions. Also, in general,
     *  the evaluator will have access to a cache of solutions.
     */
    protected val myBestSolutions: Solutions = Solutions()

    /**
     *  Whenever the current solution is assigned it is checked to see if it is better than the
     *  current best solution. If it is, then the best solution is updated.
     *  If true, updates to the best solution will be captured
     *  automatically to memory. The default is true.
     */
//    var saveBestSolutions: Boolean = true

    /**
     *  Indicates whether the solver allows infeasible requests
     *  to be sent to the evaluator. The default is false. That is,
     *  the solver is allowed to send infeasible problem requests for
     *  evaluation by the evaluator.
     */
    var ensureProblemFeasibleRequests: Boolean = false

    /**
     *  A read-only view of the best solutions evaluated by the solver.
     *  Not all solvers retain past solutions. Also, in general,
     *  the evaluator may have access to a cache of solutions.
     */
    @Suppress("unused")
    val bestSolutions: SolutionsIfc
        get() = myBestSolutions

    /**
     *  The recommended solution: among the archived solutions, the best one we are statistically
     *  confident is response-feasible (using [FeasibilityFirstComparator] at [recommendationCILevel]),
     *  ranked by the raw, orientation-adjusted objective; if none are confidently feasible, the
     *  least-violation solution is returned. This ordering is clock-independent, unlike the penalized
     *  objective used to guide the search within an iteration. See [penalizedIncumbent] for the
     *  penalized search-incumbent.
     */
    val bestSolution: Solution
        get() = myBestSolutions.minWithOrNull(FeasibilityFirstComparator(recommendationCILevel))
            ?: problemDefinition.badSolution()

    /**
     *  The solution this solver recommends: its [bestSolution], unless the solver selected a winner by a further
     *  procedure. ISC recommends the winner of its clean-up phase once the clean-up has run; a concurrent random restart
     *  or a portfolio with a confirmation stage recommends the confirmed winner once confirmation has run. Read this,
     *  not [bestSolution], for the answer to report: [bestSolution] is the lowest point estimate among the solutions the
     *  run made current, which for those solvers can be an unconfirmed estimate that their selection rejected.
     */
    open val recommendedSolution: Solution
        get() = bestSolution

    /**
     *  A confidence interval on the objective of the [recommendedSolution] when the solver's selection procedure gives
     *  one; otherwise null. ISC gives its clean-up interval once the clean-up has run. Every other solver gives null.
     */
    open val recommendedSolutionInterval: Interval?
        get() = null

    /**
     *  The algorithm this solver runs, or null for a solver that is not one of the algorithms
     *  KSLCore provides: a random restart (see `RandomRestartSolver.innerAlgorithm`), a portfolio,
     *  a random walk, or a user's own subclass.
     */
    open val algorithm: SolverAlgorithm?
        get() = null

    /**
     *  The penalized best-so-far — the archived solution with the smallest penalized objective.
     *  Iteration-relative (the penalty multiplier grows with the iteration counter), so this is a
     *  search incumbent for internal use (e.g., seeding or centering), NOT the reported answer.
     *  Prefer [bestSolution] for recommendations.
     */
    protected val penalizedIncumbent: Solution
        get() = myBestSolutions.orderedSolutions.firstOrNull() ?: problemDefinition.badSolution()

    /**
     *  The overall confidence level used by [bestSolution] (and the default feasibility-first
     *  screening) when testing response-constraint feasibility. Must be in (0, 1). Default 0.99.
     */
    var recommendationCILevel: Double = 0.99
        set(value) {
            require(value > 0.0 && value < 1.0) { "The recommendation CI level must be in (0,1)" }
            field = value
        }

    /**
     *  The user can supply a comparator for comparing whether one
     *  solution is smaller, equal to, or larger than another solution.
     *  If supplied, this function will be used instead of the implemented compare()
     *  function. The user can supply a function or override the
     *  compare function to specialize how solutions are compared.
     */
    var solutionComparer: Comparator<Solution>? = null

    /**
     *  The user can supply a function that will generate a neighbor
     *  for the evaluation process. If supplied, this function will be used
     *  instead of the pre-defined generateNeighbor() function. The user
     *  may also override the generateNeighbor() function when
     *  developing subclasses.
     */
    var neighborGenerator: GenerateNeighborIfc? = null

    /**
     * A variable representing an instance of the `SolutionQualityEvaluatorIfc` interface.
     * It is used to assess and evaluate the quality of a given solution.
     * The variable can hold a nullable implementation of the interface.
     */
    var solutionQualityEvaluator: SolutionQualityEvaluatorIfc? = null

    /**
     *  The maximum number of iterations permitted for the main loop. This must be
     *  greater than 0.
     */
    var maximumNumberIterations: Int = maximumIterations
        set(value) {
            require(value > 0) { "maximum number of main iterations must be > 0" }
            field = value
        }

    /**
     * The maximum number of iterations when sampling for an input feasible point
     */
    var maxFeasibleSamplingIterations = defaultMaximumFeasibleSamplingIterations
        set(value) {
            require(value > 0) { "The maximum number of samples is $value, must be > 0" }
            field = value
        }

    /**
     *  A variable that tracks the total number of simulation oracle calls.
     */
    var numOracleCalls: Int = 0
        protected set

    /**
     *  A variable that tracks the total number of simulation replications requested.
     */
    var numReplicationsRequested: Int = 0
        protected set

    /**
     *  Returns the number of times the main iteration function was called.
     */
    var iterationCounter: Int = 0
        private set

    /** Where a run of the solver is: not started, running (with what it has found so far), or ended and why. */
    private sealed class RunState {
        object NotStarted : RunState()

        class Running : RunState() {
            /** A halt was asked for while the run could still have gone on. */
            var haltRequested: Boolean = false

            /** The stopping criteria were found satisfied after an iteration. */
            var criteriaMet: Boolean = false

            /** An evaluation found no sub-streams left to run on, which stopped the run. */
            var subStreamsExhausted: Boolean = false
        }

        class Ended(val reason: String, val criteriaMet: Boolean) : RunState()
    }

    /** The state of the current or last run; set and changed only by the run's own steps. */
    private var myRunState: RunState = RunState.NotStarted

    /**
     *  Called once when a run that an exception ended is ended, before the ERROR event: releases what the run holds,
     *  such as a runner of member solvers, which a normal end releases in `mainIterationsEnded`. The default does
     *  nothing.
     */
    internal open fun runEndedWithError() {}

    /**
     *  Records that [failure] ended the run in progress, thrown by its initialization, an iteration, its stopping
     *  criteria or `mainIterationsEnded`: the reason becomes "Ended With An Error". Only a run in progress is so
     *  recorded, once; one thrown after a run has ended (by an observer of its completion) or before any run began
     *  leaves the record as it is. The caller then ends the process and calls [announceRunFailure].
     *
     *  @return true when the failure was recorded now
     */
    private fun recordRunFailure(failure: Throwable): Boolean {
        val running = myRunState as? RunState.Running ?: return false
        myRunState = RunState.Ended(SolverResult.ENDED_WITH_AN_ERROR, running.criteriaMet)
        // an interrupt that ended the run is restored now, which a blocking wait cleared when it threw, so that it also
        // ends the waits of the run's ending (for a concurrent solver's members)
        if (failure is InterruptedException) Thread.currentThread().interrupt()
        return true
    }

    /**
     *  True when the last run ended because an evaluation found no sub-streams left to run on: its reason is
     *  "No Sub-Streams Left". A composite solver that runs this one on its own evaluator stops too, since every
     *  later evaluation would find the same.
     */
    val ranOutOfSubStreams: Boolean
        get() = (myRunState as? RunState.Ended)?.reason == SolverResult.NO_SUB_STREAMS_LEFT

    /**
     *  Stops a composite solver whose inner solver [inner], run on the same evaluator, ran out of sub-streams, by
     *  throwing on what it found: the composite's run then stops as the inner one did. Call it after taking what the
     *  inner run found. Does nothing when the inner run ended otherwise, or ran on an evaluator of its own.
     */
    protected fun stopIfOutOfSubStreams(inner: Solver) {
        if (inner.ranOutOfSubStreams && inner.evaluator === evaluator) {
            throw SubStreamsExhaustedException("Solver ${inner.name}, run by solver $name, ran out of sub-streams.")
        }
    }

    /**
     *  Runs [block], a part of the run that evaluates; an evaluation that finds no sub-streams left stops the run
     *  rather than failing it. The step in progress is cut short where the evaluation was asked for; the run keeps
     *  what it has found, and ends with the reason "No Sub-Streams Left".
     */
    private inline fun stopsWhenSubStreamsRunOut(block: () -> Unit) {
        try {
            block()
        } catch (e: SubStreamsExhaustedException) {
            val running = myRunState as? RunState.Running ?: throw e
            running.subStreamsExhausted = true
            logger.warn { "Solver $name stopped: ${e.message}" }
            stopIterations("no sub-streams left")
        }
    }

    /**
     *  Runs [block], an evaluation a solver makes as its run ends (such as a confirmation of its finalists), and
     *  returns its result; null when the evaluation found no sub-streams left, which is then the reason the run
     *  ends, and the run keeps the solution it had.
     *
     *  @param what what the evaluation is, for the log
     */
    protected fun <R> unlessSubStreamsRunOut(what: String, block: () -> R): R? {
        return try {
            block()
        } catch (e: SubStreamsExhaustedException) {
            val running = myRunState as? RunState.Running ?: throw e
            running.subStreamsExhausted = true
            logger.warn { "Solver $name skipped its $what: ${e.message}" }
            null
        }
    }

    /** True once a run has been ended by an error. */
    private val runEndedWithAnError: Boolean
        get() = (myRunState as? RunState.Ended)?.reason == SolverResult.ENDED_WITH_AN_ERROR

    /**
     *  Ends the run in progress that [failure] broke: records it, ends the iterative process (a failure thrown while
     *  ending is attached to [failure]), then announces it. A failure outside a run (ending a solver that never ran)
     *  changes nothing here; it is only thrown on by the caller.
     */
    private fun failRun(failure: Throwable) {
        if (!recordRunFailure(failure)) return
        if (!myMainIterativeProcess.isEnded) {
            try {
                myMainIterativeProcess.end(ENDED_WITH_ERROR_MESSAGE)
            } catch (endFailure: Throwable) {
                attachEndFailure(failure, endFailure)
            }
        }
        announceRunFailure(failure)
    }

    /** Attaches [endFailure], thrown while ending a run that [failure] ended, to it; never to itself. */
    private fun attachEndFailure(failure: Throwable, endFailure: Throwable) {
        if (endFailure !== failure) failure.addSuppressed(endFailure)
    }

    /**
     *  Emits the ERROR event for a failure recorded by [recordRunFailure], once the run has been ended. An observer
     *  that throws does not replace [failure]: its exception is attached to it.
     */
    private fun announceRunFailure(failure: Throwable) {
        try {
            lifeCycleEmitter.emit(SolverStatus.ERROR)
        } catch (observerFailure: Throwable) {
            attachEndFailure(failure, observerFailure)
        }
    }

    /**
     *  Whether the run in progress could go on: an iteration remains, and the process has not finished by itself
     *  (out of steps, a stopping condition, or its time limit).
     */
    private fun runCouldGoOn(): Boolean =
        iterationCounter < maximumNumberIterations && !myMainIterativeProcess.isDone

    /**
     *  The initial starting solution for the algorithm. It is the responsibility
     *  of the subclass to initialize the initial solution.
     */
    protected lateinit var myInitialSolution: Solution

    /**
     *  The initial solution of the last run that set one: null before any has. A run that an error ended before it
     *  set its own leaves the previous run's.
     */
    @Suppress("unused")
    val initialSolution: Solution?
        get() = if (::myInitialSolution.isInitialized) myInitialSolution else null

    /**
     *  An initial starting point for the solver. If supplied, this point
     *  will be used instead of the returned value of the startingPoint() function.
     *  The default is null, which indicates that the function should be called
     *  to obtain the initial starting point.
     *
     *  The starting point must be a valid point in the input space.
     *  It must also be input-feasible.
     *
     */
    var startingPoint: InputMap? = null
        set(value) {
            if (value != null) {
                require(value.isNotEmpty()) { "Starting point must not be empty" }
                require(problemDefinition == value.problemDefinition) { "Starting point must be of the same problem as the evaluator" }
                require(problemDefinition.validate(value)) { "Starting point is not valid" }
                require(value.isInputFeasible()) { "The supplied starting point must be feasible with respect to the problem" }
            }
            field = value
//            println("In setStartingPoint(): value = ${value?.inputValues?.joinToString()}")
        }

    /**
     *  The initial point associated with the initial solution.
     */
    @Suppress("unused")
    val initialPoint: InputMap?
        get() = if (::myInitialSolution.isInitialized) myInitialSolution.inputMap else null

    /**
     *  The previous solution in the sequence of solutions.
     */
    var previousSolution: Solution = problemDefinition.badSolution()
        protected set

    /**
     *  The previous point in the solution process. It is associated with the
     *  previous solution.
     */
    @Suppress("unused")
    val previousPoint: InputMap
        get() = previousSolution.inputMap

    /**
     *  The difference between the current solution's penalized objective function value
     *  and the previous solution's penalized objective function value.
     */
    val penalizedSolutionGap: Double
        get() = penalizedDifference(currentSolution, previousSolution)

    /**
     *  The difference between the current solution's unpenalized objective function value
     *  and the previous solution's unpenalized objective function value.
     */
    @Suppress("unused")
    val unPenalizedSolutionGap: Double
        get() = currentSolution.estimatedObjFncValue - previousSolution.estimatedObjFncValue

    /**
     *  The current (or last) solution that was accepted as a possible
     *  solution to recommend for the solver. It is the responsibility
     *  of the subclass to determine the current solution.
     */
    var currentSolution: Solution = problemDefinition.badSolution()
        protected set(value) {
            // save the previous solution
            previousSolution = field
            // update the current solution
            field = value
            myBestSolutions.add(value)
        }

    /**
     * Represents the current point (input settings) of the solver
     * during its iterative process.
     *
     * This value is derived from the `inputMap` of the currently active solution,
     * which reflects the solver's progress in finding optimal or improved solutions.
     * It is critical in defining the context for later operations such as
     * generating neighbors, evaluating solutions, or updating the current solution.
     *
     * The property is read-only and provides an up-to-date snapshot of the solver's
     * current position in the problem's solution space.
     */
    val currentPoint: InputMap
        get() = currentSolution.inputMap

    /**
     *  Many algorithms compare solutions. This factor serves as the criteria
     *  when comparing two solutions such that if the solutions are within this value
     *  they are considered equal. The default is [defaultSolutionPrecision].
     *  Algorithms may or may not use this criterion.
     */
    @Suppress("unused")
    var solutionPrecision: Double = defaultSolutionPrecision
        set(value) {
            require(value > 0) { "The default solution precision must be a positive value." }
            field = value
        }

    /**
     *  Causes the solver to be initialized. It will then
     *  be in a state that allows for the running of the iterations.
     */
    fun initialize() {
        myMainIterativeProcess.initialize()
    }

    /**
     *  Checks if the iterative process has additional iterations to execute.
     *  This does not check other stopping criteria related to solution
     *  quality or convergence. This is about how many iterations have been
     *  executed from the maximum specified.
     */
    @Suppress("unused")
    fun hasNextIteration(): Boolean {
        return myMainIterativeProcess.hasNextStep()
    }

    /**
     *  Runs the next iteration. Only valid if the solver has been
     *  initialized and there are additional iterations to run.
     *  An exception thrown by the iteration ends the run with the reason "Ended With An Error", as in
     *  [runAllIterations], and is thrown on: the run is over, and takes no further iteration until the solver is
     *  initialized again. Asking for a step that does not exist is a misuse, not such a failure.
     */
    @Suppress("unused")
    fun runNextIteration() {
        myMainIterativeProcess.runNext()
    }

    /**
     *   Causes the solver to run all iterations until its stopping
     *   criteria is met, or the maximum number of iterations has been reached.
     *   An exception (or error) thrown by the run's initialization, an iteration, its stopping criteria or
     *   `mainIterationsEnded` ends the run with the reason "Ended With An Error" and is thrown on. Calling this while a
     *   run stepped with [runNextIteration] is in progress is a misuse: it throws an IllegalStateException and leaves
     *   that run as it is.
     */
    @Suppress("unused")
    fun runAllIterations() {
        // a run stepped with runNextIteration is in progress: running all iterations now is a misuse, which leaves it
        // as it is
        if (myMainIterativeProcess.isStepCompleted) {
            throw IllegalStateException(
                "Solver $name: a run stepped with runNextIteration() is in progress; end it with endIterations() " +
                        "before calling runAllIterations()."
            )
        }
        try {
            myMainIterativeProcess.run()
        } catch (e: Throwable) {
            // Catches anything that breaks the internal loop or initialization; a failure of the solver's own
            // steps was recorded, and the run ended, where it happened
            failRun(e)
            // Re-throw so the framework user knows their run failed.
            throw e
        }
    }

    /**
     *  For a solver run by a concurrent runner: asked as each run starts, after the run is initialized. True means
     *  the runner has asked for a stop, and the run is halted as if `stopIterations` had been called during it. A
     *  stop sent to the solver before its run began would otherwise be cleared by that initialization.
     */
    internal var stopRequestedByRunner: (() -> Boolean)? = null

    /** True while a run is in progress and a stop has been requested for it. */
    internal val isHaltRequested: Boolean
        get() = (myRunState as? RunState.Running)?.haltRequested == true

    /** Guards [myInnerSolver], so a stop is either forwarded to the inner solver or seen by it as its run starts. */
    private val myInnerSolverLock = Any()

    /** The solver this solver is running inside one of its own iterations, if any. */
    private var myInnerSolver: Solver? = null

    /**
     *  Runs [inner] to its end inside one of this solver's iterations, so that a stop sent to this solver reaches it:
     *  while [inner] runs, [stopIterations] forwards the stop to it, and a stop that arrives before [inner]'s run has
     *  initialized (which clears any earlier stop) is seen by [inner] as its run starts. ISC runs its niching genetic
     *  algorithm and COMPASS searches this way, and a sequential random restart its inner solver.
     *
     *  @param inner the solver to run; it must not be running already
     */
    internal fun runInnerSolver(inner: Solver) {
        val previous = inner.stopRequestedByRunner
        synchronized(myInnerSolverLock) {
            // read under the lock that stopIterations forwards under, so a stop written on another thread is seen
            inner.stopRequestedByRunner = {
                synchronized(myInnerSolverLock) { isHaltRequested } || previous?.invoke() == true
            }
            myInnerSolver = inner
        }
        try {
            inner.runAllIterations()
        } finally {
            synchronized(myInnerSolverLock) {
                myInnerSolver = null
                inner.stopRequestedByRunner = previous
            }
        }
    }

    /**
     *  Causes a graceful stopping of the iterative processes for the solver.
     *  The inner process will complete its current iteration, and then
     *  no more outer iterations will start. A solver this one is running inside its current iteration (ISC's niching
     *  genetic algorithm or COMPASS search, a sequential random restart's inner solver) is stopped too, after its own
     *  current iteration, so the stop does not wait for that solver to finish. The run is recorded as halted only if it has not already finished: a
     *  stepped run that has used every iteration, or reached its time limit, and is then stopped keeps that limit
     *  as its reason.
     *  @param msg a message can be captured concerning why the stoppage occurred.
     */
    @Suppress("unused")
    fun stopIterations(msg: String? = null) {
        // during an iteration, the last one included, the stop cuts the run short; once the process has finished by
        // itself, it does not
        if (!myMainIterativeProcess.isDone) (myRunState as? RunState.Running)?.haltRequested = true
        // a solver running inside this one's iteration ends after its own current iteration
        synchronized(myInnerSolverLock) { myInnerSolver?.stopIterations(msg) }
        onStopRequested(msg)
        myMainIterativeProcess.stop(msg)
    }

    /**
     *  A hook invoked when stopIterations() is called, before the solver's own iterative
     *  process is signaled to stop. The stop flag of the iterative process is only checked
     *  between outer iterations, so a composite solver that blocks inside an iteration
     *  waiting on inner solvers (possibly running on other threads) overrides this to
     *  forward the stop request to those in-flight inner solvers. The default does nothing.
     *
     *  @param msg the message supplied to stopIterations, possibly null
     */
    protected open fun onStopRequested(msg: String?) {
    }

    /**
     *  Ends a run stepped with [runNextIteration], or a solver initialized and not yet run. Use stopIterations() to
     *  cause a graceful completion of inner and outer iterations. The run is recorded as halted only if it could have
     *  gone on: a run that has used every iteration, or reached its time limit, records that limit as its reason. A run
     *  that an exception ended is over already, and this does nothing; ending a run that ended normally is a misuse,
     *  which the iterative process refuses with an exception.
     *  @param msg a message to capture for why the iterations were ended
     */
    @Suppress("unused")
    fun endIterations(msg: String? = null) {
        // a run an error ended is over already
        if (runEndedWithAnError && myMainIterativeProcess.isEnded) return
        // a halt only if the run could have gone on: a stepped run that used every iteration, or reached its time
        // limit, and is then ended was not cut short
        val running = myRunState as? RunState.Running
        if (running != null && runCouldGoOn()) running.haltRequested = true
        myMainIterativeProcess.end(msg)
    }

    /**
     *  Clears the best solutions captured by the solver. The solver will retain
     *  all best solutions that have been observed until they are cleared, even
     *  with repeated use.
     */
    @Suppress("unused")
    fun clearBestSolutions() {
        myBestSolutions.clear()
    }

    /**
     * Recognizing the need to be able to compare solutions that may have sampling error,
     * the user can override this function to provide more extensive comparison or supply
     * an instance of the [Comparator<Solution>] interface via the [solutionComparer] property
     * Returns -1 if first is less than the second solution, 0 if the solutions are to be considered
     * equivalent, 1 if the first is larger than the second solution.
     *
     * @param first the first solution within the comparison
     * @param second the second solution within the comparison
     * @return -1 if the first solution is less than the second solution, 0 if the solutions are to be considered
     *   equivalent, and 1 if the first is larger than the second solution.
     */
    override fun compare(first: Solution, second: Solution): Int {
        val (a, b) = atCommonEvaluation(first, second)
        return solutionComparer?.compare(a, b) ?: a.compareTo(b)
    }

    /**
     *  Restamps two solutions onto a common evaluation number, the later of the two, and returns
     *  them in the order supplied.
     *
     *  A dynamic penalty scales a violation by a factor that grows with the evaluation number, so
     *  that a search may roam infeasible early and is pushed toward feasibility later. That factor
     *  belongs to the moment of comparison, not to the moment either solution happened to be
     *  evaluated. Judging an incumbent at the clock it was born with against a challenger at the
     *  current one penalizes the challenger harder for the same violation, by the ratio of the two
     *  clocks, and the effect compounds: while the incumbent stands its clock does not advance, so
     *  the bar rises against every later candidate and more effort makes matters worse rather than
     *  better. A search started outside the feasible region can be frozen on its starting point.
     *
     *  Using the later of the two clocks needs no solver state, is right when two archived
     *  solutions are compared, and keeps the intended semantics: late comparisons are stricter
     *  about feasibility than early ones, but both sides of any one comparison meet the same
     *  standard. Restamping is free for a solution already at that number.
     */
    protected fun atCommonEvaluation(first: Solution, second: Solution): Pair<Solution, Solution> {
        val evaluationNumber = maxOf(first.evaluationNumber, second.evaluationNumber)
        return first.atEvaluation(evaluationNumber) to second.atEvaluation(evaluationNumber)
    }

    /**
     *  The difference between two solutions' penalized objective function values, both judged at
     *  a common evaluation number. See [atCommonEvaluation] for why the clock has to be shared.
     *
     *  Solvers that decide by the size of a difference rather than by its sign -- an acceptance
     *  probability, say -- need this rather than subtracting the two penalized values directly,
     *  because a difference inflated by mismatched clocks does not merely mislead about which
     *  solution is better; it distorts by how much.
     */
    protected fun penalizedDifference(first: Solution, second: Solution): Double {
        val (a, b) = atCommonEvaluation(first, second)
        return a.recordedPenalizedObjFncValue - b.recordedPenalizedObjFncValue
    }

    /**
     *  A comparator that judges every solution at ONE evaluation number, and is therefore safe to
     *  sort with.
     *
     *  [compare] deliberately judges each PAIR at the later of that pair's two clocks, which is
     *  right for a single comparison and is what stops an incumbent being defended by a smaller
     *  penalty multiplier than its challengers carry. It is not a total order: three solutions can
     *  be compared at three different multipliers, and the ordering they imply can contain a
     *  cycle. A `Comparator` with a cycle breaks the contract sorting requires, and the result is
     *  undefined -- it may throw, or it may silently return an order the comparator itself
     *  disagrees with.
     *
     *  So ordering a collection is a different operation from comparing a pair, and needs a fixed
     *  clock. Use this to sort; use [compare] to decide between two.
     *
     *  @param evaluationNumber the clock every solution is judged at
     */
    fun comparatorAt(evaluationNumber: Int): Comparator<Solution> = Comparator { first, second ->
        val scorer = SolutionScorer(evaluationNumber)
        val a = scorer.at(first)
        val b = scorer.at(second)
        solutionComparer?.compare(a, b) ?: a.compareTo(b)
    }

    /**
     *  The clock this solver's decisions should be taken at: the evaluator's own.
     *
     *  Prefer this to deriving a clock from whatever solutions are in hand. `maxOf` over a
     *  collection is a reasonable fallback where no evaluator is in scope, but it makes the clock
     *  a function of the collection, so the same solution can be scored differently depending on
     *  what it is being scored beside.
     */
    val currentEvaluationClock: Int
        get() = evaluator.evaluationClock

    /**
     *  A scorer at [currentEvaluationClock]. Use it for any decision taken over more than one
     *  solution — population fitness, an archive fitted to a surrogate, an incumbent compared
     *  against a challenger — so that the whole decision sits inside one subproblem of the penalty
     *  sequence. See [ksl.simopt.evaluator.SolutionScorer].
     */
    val scorerNow: SolutionScorer
        get() = SolutionScorer(currentEvaluationClock)

    /** A scorer at an explicit clock. */
    fun scorerAt(evaluationNumber: Int): SolutionScorer = SolutionScorer(evaluationNumber)

    /**
     *  Orders solutions best-first at a single clock -- the latest any of them carries -- so that
     *  the ordering is a genuine total order.
     *
     *  The returned list holds the ORIGINAL solutions, not restamped copies: a solution's
     *  evaluation number takes part in its equality, so handing back copies would break callers
     *  that match a sorted element against one they already hold.
     *
     *  **One caveat this cannot remove.** Fixing the clock makes the ORDERING well defined given a
     *  well-behaved [solutionComparer]. A comparer that is itself intransitive stays intransitive:
     *  `PenalizedObjectiveFunctionConfidenceIntervalComparator` reports two solutions as equal
     *  when a confidence interval on their difference contains the indifference zone, and
     *  "statistically indistinguishable" is famously not transitive — a ties with b, b ties with
     *  c, and a is clearly better than c. Nothing in the library installs it, but it is public and
     *  can be set as [solutionComparer], and then this ordering inherits the problem. Use such a
     *  comparer to decide between two candidates, not to rank a population.
     */
    fun orderedBestFirst(solutions: List<Solution>): List<Solution> {
        if (solutions.size <= 1) return solutions
        return solutions.sortedWith(comparatorAt(solutions.maxOf { it.evaluationNumber }))
    }

//    /**
//     *  This comparator is used to compare a new current solution to the previous best solution within
//     *  the updateBestSolution() function. The default behavior is to use a confidence interval
//     *  on the penalized objective function value to determine if the new solution is better. The
//     *  default is a 95 percent confidence interval with 0.0 indifference zone. The user can change
//     *  this comparator or revise how the updateBestSolution() function is implemented.
//     */
//    var bestSolutionComparator: Comparator<Solution> = PenalizedObjectiveFunctionConfidenceIntervalComparator()
//
//    /**
//     *  Used when the current solution is updated to (if necessary) update the current best solution.
//     *  If two solutions are considered statistically the same, then the one with more samples is used.
//     */
//    protected open fun updateBestSolution(possiblyBetter: Solution) {
//        if (bestSolutionComparator.compare(possiblyBetter, bestSolution) < 0) {
//            bestSolution = possiblyBetter
//            logger.trace { "Solver: $name : best solution set to $bestSolution" }
//        } else if (bestSolutionComparator.compare(possiblyBetter, bestSolution) == 0) {
//            // if statistically the same, prefer the one that has more samples
//            if (possiblyBetter.count > bestSolution.count) {
//                bestSolution = possiblyBetter
//                logger.trace { "Solver: $name : best solution set to $bestSolution" }
//            } else if (possiblyBetter.count == bestSolution.count) {
//                // if they have the same number of samples, prefer the one that has a lower penalized objective function value
//                bestSolution = minimumSolution(possiblyBetter, bestSolution)
//            }
//        }
//    }

    /** Returns the smaller of the two solutions. Ties result in the first solution
     * being returned. This function uses the supplied comparator.
     *
     * @param first the first solution within the comparison
     * @param second the second solution within the comparison
     * @param comparator the comparator to use for the comparison. By default, the
     * comparison is based on the values of the penalized objective function values.
     */
    @Suppress("unused")
    fun minimumSolution(
        first: Solution,
        second: Solution,
        comparator: Comparator<Solution> = PenalizedObjectiveFunctionComparator
    ): Solution {
        return if (comparator.compare(first, second) <= 0) {
            first
        } else {
            second
        }
    }

    /**
     * Defines and specifies the starting point for the solver's iterative process.
     * This function is intended to be overridden in subclasses to provide an
     * initial setting of input values for the solver.
     *
     * @return an instance of InputMap representing the initial state or starting point
     * for the solver's process.
     */
    protected abstract fun startingPoint(): InputMap

    /**
     * Defines and specifies how to get the next point for the solver's iterative process.
     * This function is intended to be overridden in subclasses to provide a
     * method for determining the next point in the search process.
     *
     * @return an instance of InputMap representing the next point
     * for the solver's process.
     */
    protected abstract fun nextPoint(): InputMap

    /**
     *  This function should contain the logic that iteratively executes until the
     *  maximum number of iterations is reached or until the stopping
     *  criteria is met.  The base implementation calls nextPoint()
     *  to determine the next point to evaluate, requests an evaluation
     *  of the point, and then updates the current solution if the
     *  resulting solution is better than the current solution. Generally,
     *  implementing startingPoint() and nextPoint() should be adequate.
     *  The property [iterationCounter] represents the current iteration
     *  within the mainIteration() function. That is, the value of [iterationCounter]
     *  is incremented prior to the execution of the mainIteration() function.
     */
    protected abstract fun mainIteration()

    /**
     *  Subclasses may implement this function to prepare the solver
     *  before running the first iteration. Generally, it is sufficient
     *  to just implement the startingPoint() function.
     */
    protected open fun initializeIterations() {
        val initialPoint = startingPoint ?: startingPoint()
        // Each solver run is an independent search: begin its penalty ramp fresh (the
        // evaluation clock stamps solutions with the evaluation number that drives
        // dynamic penalty functions), even when the evaluator has already served a
        // preliminary starting-point search, an earlier restart, or a previous run of
        // this same solver instance. This must happen after the starting point is
        // determined, because determining it may itself run a search on this evaluator.
        evaluator.resetEvaluationClock()
        myInitialSolution = requestEvaluation(initialPoint)
        currentSolution = myInitialSolution
    }

    /**
     *  Subclasses should implement this function to determine if the solver
     *  should continue running iterations. This will likely include some
     *  implementation of stopping criteria. This function should implement
     *  stopping criteria based on the quality of the solution. The number
     *  of iterations, compared to the maximum number of iterations, is automatically
     *  checked after each step in the iterative process. Unless overridden, this
     *  function returns false by default, which indicates that the solution
     *  quality criteria have not been satisfied.  This will cause the solver
     *  to iterate through all iterations of the solution process up to the
     *  maximum number of iterations. Alternatively, the user can specify
     *  an instance of the SolutionQualityEvaluatorIfc interface to
     *  determine if the solution quality has been reached.
     */
    protected open fun isStoppingCriteriaSatisfied(): Boolean {
        return solutionQualityEvaluator?.isStoppingCriteriaReached(this) ?: false
    }

    /**
     *  This function is called before the function mainIteration() is executed.
     *  Provides a hook for additional pre-iteration logic, which could
     *  be placed here instead of at the beginning of the mainIteration()
     *  function.
     */
    protected open fun beforeMainIteration() {

    }

    /**
     *  This function is called after the function mainIteration() executes.
     *  Provides a hook for additional after-iteration logic, which could
     *  be placed here instead of at the end of the mainIteration()
     *  function.
     */
    protected open fun afterMainIteration() {
    }

    /**
     *  Subclasses should implement this function to clean up after
     *  running **all** iterations.  That is, after the main iteration
     *  has stopped.  This may include such concepts as selecting
     *  the best once all iterations have completed.
     */
    protected open fun mainIterationsEnded() {

    }

    /**
     * Creates an immutable snapshot of the solver's current state.
     * This is typically called at the end of an iteration to broadcast the state
     * to any attached listeners safely.
     */
    protected open fun makeSolverStateSnapshot(): SolverStateSnapshot {
        // Grab the best solution currently tracked by the solver.
        return SolverStateSnapshot(
            iterationNumber = iterationCounter,
            numOracleCalls = numOracleCalls,
            numReplicationsRequested = numReplicationsRequested,
            bestSolutionSoFar = bestSolution,
            currentSolution = currentSolution,
            // Delegate to the subclass hook to fetch algorithm-specific state
            solverSpecificState = extractSolverSpecificState(),
            recommendedSolution = recommendedSolution,
            recommendedSolutionInterval = recommendedSolutionInterval
        )
    }

    /**
     * A hook for subclasses to inject their specific internal state metrics into the snapshot
     * without having to override the entire [makeSolverStateSnapshot] method.
     * * @return A map of algorithm-specific state variables, or null if none exist.
     */
    protected open fun extractSolverSpecificState(): Map<String, Double>? {
        return null
    }

    /**
     * Generates a neighboring point based on the current point represented by the input map.
     * This method determines the next potential point in the iterative process, either through a
     * neighbor generator or by randomizing the value of a randomly selected input variable.
     * Unless a neighborhood generator is supplied, the resulting point will be input-range feasible.
     * Thus, it may be infeasible with respect to deterministic constraints.
     * If a neighborhood generator is not supplied, the approach is to randomly select one
     * of the coordinates (inputs) and then randomly generating an input-range feasible value
     * for the selected input.
     *
     * @param currentPoint the current point represented as an instance of InputMap
     * @param rnStream an instance of RNStreamIfc used for generating random values if no neighbor generator is provided
     * @return an instance of InputMap representing the newly generated neighboring point.
     */
    protected open fun generateNeighbor(
        currentPoint: InputMap,
        rnStream: RNStreamIfc
    ): InputMap {

        val nextPoint = if (neighborGenerator != null) {
            neighborGenerator!!.generateNeighbor(currentPoint, this, ensureProblemFeasibleRequests)
        } else {
            // Note: this randomly picks a coordinate (input name) and then randomly generates an
            // input range value uniformly over its range.
            currentPoint.randomizeInputVariable(rnStream)
        }
        logger.trace { "Solver: $name : generated neighbor $nextPoint" }
        return nextPoint
    }

    /**
     * Generates a random neighbor of the current point that satisfies input feasibility constraints.
     * The method attempts to generate a feasible point by randomizing the input variables of the current point.
     * If a feasible point cannot be generated within a maximum number of iterations, an exception is thrown.
     *
     * @param currentPoint The current point in the input space from which a neighbor will be generated.
     * @param rnStream A stream of random numbers used for randomization of the input variables.
     * @return An input feasible point representing a random neighbor of the given point.
     * @throws IllegalStateException If a feasible neighbor cannot be generated within the allowed iterations.
     */
    @Suppress("unused")
    fun generateInputFeasibleNeighbor(currentPoint: InputMap, rnStream: RNStreamIfc): InputMap {
        var nextPoint = currentPoint.randomizeInputVariable(rnStream)
        var count = 0
        while (!problemDefinition.isInputFeasible(nextPoint)) {
            // the point is infeasible, so try again
            nextPoint = currentPoint.randomizeInputVariable(rnStream)
            count++
            if (count > maxFeasibleSamplingIterations) {
                // we tried a lot and were still unsuccessful
                throw IllegalStateException(
                    "Solver: $name : could not generate an input feasible random neighbor after " +
                            "$maxFeasibleSamplingIterations attempts, when sampling for an input feasible point. " +
                            "Increase the max feasible sampling iterations for this problem, don't require input " +
                            "feasibility, or use a different neighbor generator."
                )
            }
        }
        // if we get here, the point is feasible
        return nextPoint
    }

    /**
     *  Creates a request for evaluation from the input map. The number of replications
     *  for the request will be based on the property [replicationsPerEvaluation] for the
     *  solver. The resulting request will be input range-feasible but may be infeasible
     *  with respect to the problem. If the user does not allow infeasible requests by
     *  setting the [ensureProblemFeasibleRequests] to false, then this function will throw
     *  an exception if the supplied input is infeasible with respect to the deterministic
     *  constraints of the problem.
     *
     *  @param inputMap the input variables and their values for the request
     *  @return the instance of ModelInputs that can be sent for evaluation
     */
    protected fun createModelInputs(
        inputMap: InputMap,
        numReps: Int = replicationsPerEvaluation.numReplicationsPerEvaluation(this)
    ): ModelInputs {
        if (ensureProblemFeasibleRequests) {
            require(inputMap.isInputFeasible()) { "The input settings were infeasible for the problem when preparing requests." }
        }
        //TODO this is the only place where ModelInputs is being made
        numReplicationsRequested = numReplicationsRequested + numReps
        // the input map will be range-feasible but may not be problem-feasible.
        // since the input map is immutable, so is the RequestData instance
        return ModelInputs(
            problemDefinition.modelIdentifier,
            numReps,
            inputMap,
            problemDefinition.allResponseNames.toSet(),
        )
    }

    /**
     * Requests evaluations for a set of input maps. The function prepares the evaluation requests
     * from the provided inputs and then performs evaluations to generate solutions.
     *
     * @param inputs a set of input maps, where each map contains input variables and their respective values
     * @param numReps the number of replications for each of the requested evaluations
     * @param crnOption indicates if common random numbers should be used for the evaluations. The default
     * is false. If true, no caching is allowed.
     * @param cachingAllowed indicates whether the evaluations can be satisfied from a solution cache. The
     * default is true.  This will permit some (or all) the replications to be satisfied from a cache.
     * @return a list of solutions obtained after performing evaluations on the inputs
     */
    @Suppress("unused")
    protected fun requestEvaluations(
        inputs: Set<InputMap>,
        numReps: Int = replicationsPerEvaluation.numReplicationsPerEvaluation(this),
        crnOption: Boolean = false,
        cachingAllowed: Boolean = true
    ): Map<ModelInputs, Solution> {
        val caching = if (crnOption) false else cachingAllowed
        val requests = prepareModelInputs(inputs, numReps)
        return requestEvaluations(requests, crnOption, caching)
    }

    /**
     * Requests evaluations for a set of input maps. The function prepares the evaluation requests
     * from the provided inputs and then performs evaluations to generate solutions. The
     * evaluations will be performed using the common random numbers.
     *
     * @param inputs a set of input maps, where each map contains input variables and their respective values
     * @param numReps the number of replications for each of the requested evaluations
     * @return a list of solutions obtained after performing evaluations on the inputs
     */
    @Suppress("unused")
    protected fun requestEvaluationsWithCRN(
        inputs: Set<InputMap>,
        numReps: Int = replicationsPerEvaluation.numReplicationsPerEvaluation(this),
    ): Map<ModelInputs, Solution> {
        return requestEvaluations(inputs, numReps, true)
    }

    /**
     * Requests an evaluation for a single input map and returns the resulting solution.
     * The function prepares the input as an evaluation request, performs the evaluation,
     * and subsequently emits and logs the resulting solution.  CRN is not permitted for a single
     * evaluation.
     *
     * @param input an instance of InputMap representing the input variables and their values to be evaluated
     * @param numReps the number of replications for each of the requested evaluations
     * @param cachingAllowed indicates whether the evaluations can be satisfied from a solution cache. The
     * default is true.  This will permit some (or all) the replications to be satisfied from a cache.
     * @return the solution obtained after evaluating the input map
     */
    protected fun requestEvaluation(
        input: InputMap,
        numReps: Int = replicationsPerEvaluation.numReplicationsPerEvaluation(this),
        cachingAllowed: Boolean = true
    ): Solution {
        val requests = prepareModelInputs(setOf(input), numReps)
        val solutions = requestEvaluations(requests, false, cachingAllowed)
        // There was only one ModelInput prepared and it must be associated with the returned solution
        val solution = solutions[requests[0]]!!
        logger.trace { "Solver: $name : requested evaluation of $input and received $solution" }
        return solution
    }

    /**
     *  Uses the supplied [replicationsPerEvaluation] property to prepare the
     *  inputs as evaluation requests.
     *  @param inputs the input (point) values to prepare
     *  @param numReps the number of replications to be associated with each request
     *  @return the prepared requests
     */
    private fun prepareModelInputs(
        inputs: Set<InputMap>,
        numReps: Int
    ): List<ModelInputs> {
        val list = mutableListOf<ModelInputs>()
        for (input in inputs) {
            list.add(createModelInputs(input, numReps))
        }
        return list
    }

    /**
     *  Calls for the evaluation of the model inputs.
     */
    private fun requestEvaluations(
        modelInputs: List<ModelInputs>,
        crnOption: Boolean,
        cachingAllowed: Boolean
    ): Map<ModelInputs, Solution> {
        //TODO this is a long running call, consider coroutines to support this
        numOracleCalls = numOracleCalls + modelInputs.size
        val evaluationRequest =
            EvaluationRequest(problemDefinition.modelIdentifier, modelInputs, crnOption, cachingAllowed)
        try {
            return evaluator.evaluate(evaluationRequest)
        } catch (e: SubStreamsExhaustedException) {
            // nothing of the request ran: it is not counted
            numOracleCalls = numOracleCalls - modelInputs.size
            numReplicationsRequested = numReplicationsRequested - modelInputs.sumOf { it.numReplications }
            throw e
        }
    }

    override fun toString(): String {
        return """
        Solver(
            name = $name,
            problemDefinition = ${problemDefinition.name},
            maximumNumberIterations = $maximumNumberIterations,
            snapShotFrequency = $snapShotFrequency,
            ensureProblemFeasibleRequests = $ensureProblemFeasibleRequests,
            maxFeasibleSamplingIterations = $maxFeasibleSamplingIterations,
            solutionPrecision = $solutionPrecision,
            replicationsPerEvaluation = ${replicationsPerEvaluation.toString().prependIndent("    ").trimStart()},
            startingPoint = ${if (startingPoint != null) "Provided" else "Not Provided (Will Auto-Generate)"},
            neighborGenerator = ${neighborGenerator?.let { it::class.simpleName } ?: "None"},
            solutionComparer = ${solutionComparer?.let { it::class.simpleName } ?: "Default"},
            solutionQualityEvaluator = ${solutionQualityEvaluator?.let { it::class.simpleName } ?: "None"}
        )
    """.trimIndent()
    }

    /**
     *  Structured, ordered snapshot of the solver's configuration —
     *  the same fields the [toString] implementations expose, in a
     *  form that downstream consumers can iterate (reporting,
     *  machine-readable summary artifacts, "compare two runs"
     *  tooling).
     *
     *  Subclasses override by `super.configurationProperties + linkedMapOf(...)`
     *  so the inherited base fields appear first, followed by the
     *  subclass's own additions.  Insertion order is preserved via
     *  [LinkedHashMap] so consumers can rely on a stable
     *  presentation order.
     *
     *  Values are stringified for portability — TOML, CSV, and HTML
     *  tables all consume strings cleanly without type-detection
     *  concerns.  Numeric consumers can re-parse as needed.
     */
    open val configurationProperties: Map<String, String>
        get() = linkedMapOf(
            "name" to (name ?: ""),
            "problemDefinition" to problemDefinition.name,
            "maximumNumberIterations" to maximumNumberIterations.toString(),
            "snapShotFrequency" to snapShotFrequency.toString(),
            "ensureProblemFeasibleRequests" to ensureProblemFeasibleRequests.toString(),
            "maxFeasibleSamplingIterations" to maxFeasibleSamplingIterations.toString(),
            "solutionPrecision" to solutionPrecision.toString(),
            "replicationsPerEvaluation" to replicationsPerEvaluation.toString(),
            "startingPoint" to if (startingPoint != null) "Provided" else "Auto-generated",
            "neighborGenerator" to (neighborGenerator?.let { it::class.simpleName } ?: "None"),
            "solutionComparer" to (solutionComparer?.let { it::class.simpleName } ?: "Default"),
            "solutionQualityEvaluator" to (solutionQualityEvaluator?.let { it::class.simpleName } ?: "None")
        )

    /**
     * Prints the current results of the optimization run to the console.
     * This includes details about the solver's performance,
     */
    fun printResults() {
        println(solverResult)
    }

    /**
     * Captures the current results of the optimization run.
     * Guarantees a valid result object, returning a pending state if not yet executed.
     */
    val solverResult: SolverResult
        get() {
            val sName = this.name ?: this::class.simpleName ?: "UnknownSolver"
            val pName = this.problemDefinition.name

            // 1. Return the informative "NotExecuted" state if no work has been done
            // a run an error ended reports the error, however early it came
            if (!runEndedWithAnError && iterationCounter == 0 && evaluator.totalEvaluatorCalls == 0) {
                return SolverResult.NotExecuted(sName, pName)
            }

            // 2. Gather the newly refactored metrics
            val evalMetrics = EvaluatorMetrics(
                totalEvaluatorCalls = this.evaluator.totalEvaluatorCalls,
                totalDesignPointsEvaluated = this.evaluator.totalDesignPointsEvaluated,
                totalReplicationsRequested = this.evaluator.totalReplicationsRequested,
                totalOracleReplications = this.evaluator.totalOracleReplications,
                totalCachedReplications = this.evaluator.totalCachedReplications
            )

            // 3. Return the completed state
            return SolverResult.Completed(
                solverName = sName,
                problemName = pName,
                initialSolution = this.initialSolution,
                currentSolution = this.currentSolution,
                bestSolution = this.bestSolution,
                totalIterations = this.iterationCounter,
                evaluatorMetrics = evalMetrics,
                // during a run, what its last iteration found, and once it has ended, what it found then; asking the
                // criteria again could spend replications and contradict the recorded reason
                isStoppingCriteriaMet = when (val state = myRunState) {
                    is RunState.Ended -> state.criteriaMet
                    is RunState.Running -> state.criteriaMet
                    else -> this.isStoppingCriteriaSatisfied()
                },
                executionTimeMillis = this.iterativeProcess.elapsedExecutionTime.inWholeMilliseconds
            ).also {
                it.terminationReason = (myRunState as? RunState.Ended)?.reason ?: SolverResult.NOT_FINISHED
                it.recommendedSolution = recommendedSolution
                it.recommendedSolutionInterval = recommendedSolutionInterval
            }
        }

    protected inner class MainIterativeProcess :
        IterativeProcess<MainIterativeProcess>("${name}:SolverMainIterativeProcess") {

        /** Runs [block], a part of the solver's own run; an exception thrown by it ends the run with an error. */
        private inline fun <R> failsTheRun(block: () -> R): R {
            try {
                return block()
            } catch (e: Throwable) {
                // the run in progress is over: no further step is taken, and a new run starts from a fresh
                // initialization
                failRun(e)
                throw e
            }
        }

        override fun initializeIterations() {
            super.initializeIterations()
            iterationCounter = 0
            myRunState = RunState.Running()
            failsTheRun { initializeRun() }
        }

        private fun initializeRun() {
            //     numTimesBestSolutionUpdated = 0
            numOracleCalls = 0
            numReplicationsRequested = 0
            currentSolution = problemDefinition.badSolution()
            //  bestSolution = problemDefinition.badSolution()
            myBestSolutions.clear()
//            println("Solver: initializeIterations(): reset current solution, the best solution, and cleared best solutions")
//            println("current solution: ${currentSolution.asString()}")
//            println("best solution: ${bestSolution.asString()}")
//            println("best solutions size ${myBestSolutions.size}")
            logger.debug { "Initializing Iterations: Resetting solver evaluation counters for solver: $name" }
            // running out here leaves the run with no iteration to take; its initialization still completes
            stopsWhenSubStreamsRunOut { this@Solver.initializeIterations() }
            // a stop its runner asked for before the run began, cleared above, still applies
            if (stopRequestedByRunner?.invoke() == true) this@Solver.stopIterations("stop requested before the run began")
            if (::myInitialSolution.isInitialized) {
                val solution = myInitialSolution
                logger.debug { "Initialized solver $name : penalized objective function value: ${solution.recordedPenalizedObjFncValue}" }
                logger.trace { "Initial solution = $solution" }
            }
            lifeCycleEmitter.emit(SolverStatus.INITIALIZED)
            if(iterationEmitter.isObserved){
                iterationEmitter.emit(makeSolverStateSnapshot())
            }
            lifeCycleEmitter.emit(SolverStatus.STARTED)
        }

        override fun hasNextStep(): Boolean {
            // a run that ran out of sub-streams takes no further iteration
            if ((myRunState as? RunState.Running)?.subStreamsExhausted == true) return false
            return (iterationCounter < maximumNumberIterations)
        }

        /**
         *  This function is called after each iteration (step) is completed.
         *  The number of iterations is automatically checked. This function allows
         *  for the inclusion of additional stopping criteria through the implementation
         *  of the isStoppingCriteriaSatisfied() function, which subclasses can
         *  provide.
         */
        override fun checkStoppingCondition() {
            var criteriaMet = false
            // a test of the criteria may evaluate, as COMPASS's test of local optimality does
            failsTheRun { stopsWhenSubStreamsRunOut { criteriaMet = isStoppingCriteriaSatisfied() } }
            if (criteriaMet) {
                (myRunState as? RunState.Running)?.criteriaMet = true
                stop()
            }
        }

        override fun nextStep(): MainIterativeProcess? {
            return if (!hasNextStep()) {
                null
            } else this
        }

        override fun runStep() = failsTheRun { stopsWhenSubStreamsRunOut { runIteration() } }

        private fun runIteration() {
            myCurrentStep = nextStep()
            logger.trace { "Executing beforeMainIteration(): iteration = $iterationCounter of solver $name" }
            beforeMainIteration()
            iterationCounter++
            logger.debug { "Running: iteration = $iterationCounter of solver name: $name" }
            mainIteration()
            if (iterationCounter % snapShotFrequency == 0 && iterationEmitter.isObserved) {
                val snapshot = makeSolverStateSnapshot()
                iterationEmitter.emit(snapshot)
            }

            logger.debug { "Completed: iteration = $iterationCounter of $maximumNumberIterations iterations : penalized objective function value: ${currentSolution.recordedPenalizedObjFncValue}" }
            logger.trace { "Executing afterMainIteration(): iteration = $iterationCounter of solver $name" }
            afterMainIteration()
        }

        override fun endIterations() {
            if (runEndedWithAnError) {
                // the run ended with an error: its reason stands, and it is not completed as a normal run is; what it
                // holds is released
                try {
                    runEndedWithError()
                } finally {
                    super.endIterations()
                }
                logger.debug { "Ended: solver $name iterations, after an error." }
                return
            }
            logger.trace { "Executing mainIterationsEnded(): iteration = $iterationCounter of $maximumNumberIterations" }
            failsTheRun { mainIterationsEnded() }
            logger.trace { "Executed mainIterationsEnded(): iteration = $iterationCounter of $maximumNumberIterations" }
            // From what the run found as it went: the criteria are not asked again here, since a run ended before
            // it started has nothing they could read, and asking repeats what they report.
            // a run ended before it started (not running) was halted
            val running = myRunState as? RunState.Running
            val criteriaMet = running?.criteriaMet ?: false
            val reason = when {
                running == null -> SolverResult.HALTED_BEFORE_COMPLETION
                running.subStreamsExhausted -> SolverResult.NO_SUB_STREAMS_LEFT
                criteriaMet -> SolverResult.STOPPING_CRITERIA_SATISFIED
                running.haltRequested -> SolverResult.HALTED_BEFORE_COMPLETION
                iterationCounter >= maximumNumberIterations -> SolverResult.MAXIMUM_ITERATIONS_REACHED
                endingStatus == IterativeProcessIfc.EndingStatus.EXCEEDED_EXECUTION_TIME -> SolverResult.MAXIMUM_EXECUTION_TIME_REACHED
                else -> SolverResult.HALTED_BEFORE_COMPLETION
            }
            myRunState = RunState.Ended(reason, criteriaMet)
            super.endIterations()
            logger.debug { "Ended: solver $name iterations." }
            lifeCycleEmitter.emit(SolverStatus.COMPLETED)
        }

    }

    companion object {

        /** The message an iterative process is ended with when an exception ended its run. */
        private const val ENDED_WITH_ERROR_MESSAGE = "ended with an error"

        /**
         *  Many algorithms compare solutions. This factor serves as the default precision
         *  between two solutions such that if the solutions are within this value
         *  they are considered equal. The default is 0.001
         */
        var defaultSolutionPrecision: Double = 0.001
            set(value) {
                require(value > 0) { "The default solution precision must be a positive value." }
                field = value
            }

        /**
         * Represents the default number of replications to be performed during an evaluation.
         *
         * This parameter defines the number of times a specific evaluation process should be repeated
         * to ensure consistency and reliability of the results. The value must always be a positive
         * integer greater than zero.
         *
         * A change to this value will affect all subsequent evaluations relying on
         * the default replication count.
         *
         * @throws IllegalArgumentException if the value set is not greater than zero.
         */
        @JvmStatic
        @Suppress("unused")
        var defaultReplicationsPerEvaluation = 30
            set(value) {
                require(value > 0) { "The default replications per evaluation must be a positive value." }
                field = value
            }

        /**
         * Logger instance used for logging messages.
         * Utilizes the KotlinLogging framework to facilitate structured and leveled logging.
         */
        @JvmStatic
        val logger: KLogger = KotlinLogging.logger {}

        /**
         * Creates and configures a stochastic hill climber to solve the given problem definition using
         * a simulation-based evaluation approach. The default configuration has the evaluator
         * configured to use a solution cache.
         *
         * @param problemDefinition The definition of the optimization problem to solve, including parameters and constraints.
         * @param modelBuilder An interface for building the simulation model required for evaluations.
         * @param startingPoint Optional initial coordinates to start the optimization.
         * If left null, the solver will automatically generate a random feasible starting point upon initialization.
         * @param maxIterations The maximum number of hill climbing iterations to perform.
         * @param replicationsPerEvaluation The number of simulations or evaluations performed per solution to estimate its quality.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider, so each solver has its own streams
         * @return A configured instance of the `StochasticHillClimber` ready to begin optimization.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createStochasticHillClimberSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = StochasticHillClimber.shcDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions()
        ): StochasticHillClimber {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            return assembleStochasticHillClimber(
                problemDefinition, evaluator, startingPoint, maxIterations, replicationsPerEvaluation,
                streamNum, streamProvider, name
            )
        }

        /**
         * Creates a stochastic hill climber that evaluates with an evaluator the caller supplies, in place of one
         * built from a model builder. This is the form a concurrent run uses for each member, with
         * that member's private evaluator. Every other parameter means what it means in the
         * model-builder form, `createStochasticHillClimberSolver(problemDefinition, modelBuilder, ...)`, and takes the same default, so both forms give
         * the same solver for the same settings.
         *
         * @param problemDefinition the problem to solve; the same problem the evaluator serves
         * @param evaluator the evaluator the solver uses for every evaluation
         * @return a configured stochastic hill climber
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createStochasticHillClimberSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = StochasticHillClimber.shcDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null
        ): StochasticHillClimber = assembleStochasticHillClimber(
            problemDefinition, evaluator, startingPoint, maxIterations, replicationsPerEvaluation,
            streamNum, streamProvider, name
        )

        /** The one place a stochastic hill climber is put together, for both factory forms and restarts. */
        private fun assembleStochasticHillClimber(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            startingPoint: MutableMap<String, Double>?,
            maxIterations: Int,
            replicationsPerEvaluation: Int,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?
        ): StochasticHillClimber {
            val solver = StochasticHillClimber(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                maximumIterations = maxIterations,
                replicationsPerEvaluation = replicationsPerEvaluation,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
            if (startingPoint != null) {
                solver.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return solver
        }

        /**
         * Assembles a RandomRestartSolver from an inner-solver builder, choosing the
         * sequential (single reused instance) or concurrent (factory-per-restart)
         * construction based on the requested concurrency. Shared by the
         * createRandomRestart* factories that support concurrent restarts.
         *
         * The inner-solver builder is invoked with the evaluator the instance must be
         * bound to and a suggested name. It MUST return a fresh instance per call whose
         * collaborators (stream providers, cooling schedules, samplers, operators) are
         * private to that instance — under concurrent restarts, instances run on
         * different threads.
         */
        private fun assembleRandomRestartSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            evaluator: Evaluator,
            innerSolverBuilder: (EvaluatorIfc, RNStreamProviderIfc?, String?) -> Solver,
            maxNumRestarts: Int,
            concurrentRestarts: Int,
            concurrentOptions: ConcurrentRunOptions,
            parallelOptions: ParallelEvaluationOptions,
            replicationsPerEvaluation: Int,
            experimentRunParameters: ExperimentRunParametersIfc?,
            startingPoint: MutableMap<String, Double>?,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?
        ): RandomRestartSolver {
            require(concurrentRestarts >= 1) { "concurrentRestarts must be >= 1" }
            val restartSolver = if (concurrentRestarts > 1) {
                require(parallelOptions.canCombineWithConcurrentRestarts(concurrentRestarts)) {
                    "Parallel evaluation (parallelOptions.enabled) and concurrent restarts are mutually " +
                            "exclusive: the concurrency budget is spent at the restart level and inner solvers " +
                            "evaluate sequentially. Disable one of them."
                }
                RandomRestartSolver(
                    problemDefinition = problemDefinition,
                    evaluator = evaluator,
                    // each restart draws its solver-side streams from its own sub-stream of them
                    solverFactory = SolverFactoryIfc { memberEvaluator, memberIndex, memberName ->
                        innerSolverBuilder(memberEvaluator, MemberStreamProvider.forMember(memberIndex), memberName)
                    },
                    memberEvaluatorFactory = PooledMemberEvaluatorFactory(
                        problemDefinition = problemDefinition,
                        modelBuilder = modelBuilder,
                        baseRunParameters = experimentRunParameters,
                        substreamBlockSize = concurrentOptions.substreamBlockSize
                    ),
                    maxNumRestarts = maxNumRestarts,
                    concurrentRestarts = concurrentRestarts,
                    concurrentOptions = concurrentOptions,
                    replicationsPerEvaluation = FixedReplicationsPerEvaluation(replicationsPerEvaluation),
                    streamNum = streamNum,
                    streamProvider = streamProvider,
                    name = name
                )
            } else {
                // Sequential: one reused inner instance bound to the (shared) evaluator —
                // the historical construction, byte-for-byte.
                RandomRestartSolver(
                    restartingSolver = innerSolverBuilder(evaluator, null, name),
                    maxNumRestarts = maxNumRestarts,
                    streamNum = streamNum,
                    streamProvider = streamProvider,
                    name = name
                )
            }
            // The random restart solver orchestrates the starting points. The user's specific
            // point seeds the outer driver (and, in concurrent mode, restart 0).
            if (startingPoint != null) {
                restartSolver.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return restartSolver
        }

        /**
         * Creates and configures a simulated annealing optimization algorithm for a given problem definition.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param maxNumRestarts The maximum number of restarts to be performed.
         * @param startingPoint An optional starting point. If provided, the FIRST run of the solver will begin here.
         * All subsequent restarts will begin at purely random, auto-generated coordinates
         * @param maxIterations The maximum number of iterations the algorithm will run. Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise. Defaults to 30.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number for the outer random-restart driver; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams for the outer driver; defaults to a fresh RNStreamProvider
         * @param parallelOptions selects and configures parallel evaluation of multi-point requests;
         * mutually exclusive with concurrentRestarts greater than 1
         * @param concurrentRestarts the number of restarts allowed to run at the same time, each on its own
         * worker with private evaluation resources (a fresh solution cache of its own and no
         * simulation run cache: `solutionCache` and `simulationRunCache` serve sequential restarts only;
         * restart k draws its solver-side streams from sub-stream k of them, so restarts are independent); 1 (the default) preserves the sequential behavior
         * @param concurrentOptions stream-block size and optional confirmation stage for concurrent restarts
         * @return An instance of RandomRestartSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRandomRestartStochasticHillClimberSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            maxNumRestarts: Int = defaultMaxRestarts,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = StochasticHillClimber.shcDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            concurrentRestarts: Int = 1,
            concurrentOptions: ConcurrentRunOptions = ConcurrentRunOptions()
        ): RandomRestartSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            // A hill climber's collaborators are all instance-private: a fresh provider sequentially,
            // and concurrently one positioned at its restart's sub-stream.
            val innerSolverBuilder = { innerEvaluator: EvaluatorIfc, memberStreams: RNStreamProviderIfc?, innerName: String? ->
                assembleStochasticHillClimber(
                    problemDefinition, innerEvaluator, null, maxIterations, replicationsPerEvaluation,
                    0, memberStreams ?: RNStreamProvider(), innerName
                )
            }
            // streamNum/streamProvider configure the outer random-restart driver (the returned solver);
            // the inner solver keeps its own provider.
            val restartSolver = assembleRandomRestartSolver(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                evaluator = evaluator,
                innerSolverBuilder = innerSolverBuilder,
                maxNumRestarts = maxNumRestarts,
                concurrentRestarts = concurrentRestarts,
                concurrentOptions = concurrentOptions,
                parallelOptions = parallelOptions,
                replicationsPerEvaluation = replicationsPerEvaluation,
                experimentRunParameters = experimentRunParameters,
                startingPoint = startingPoint,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
            return restartSolver
        }

        /**
         * Creates a configured Simulated Annealing solver ready for execution.
         *
         * This factory handles the instantiation of the underlying [Evaluator] and binds it to the
         * [SimulatedAnnealing] algorithm. It also allows for the injection of a specific starting point
         * and delegates initial temperature calculations to the provided [TemperatureConfiguration].
         *
         * @param problemDefinition The formal definition of the optimization problem (variables, constraints, objectives).
         * @param modelBuilder The builder responsible for constructing the simulation model for evaluations.
         * @param startingPoint Optional initial coordinates to start the optimization.
         * If left null, the solver will automatically generate a random feasible starting point upon initialization.
         * @param temperatureConfiguration Dictates whether the solver uses a statically defined temperature or
         * autonomously calibrates its starting temperature via a random walk.
         * Defaults to [TemperatureConfiguration.AutoCalibrate].
         * @param coolingSchedule The strategy for reducing the temperature over time. Defaults to an
         * [ExponentialCoolingSchedule].
         * @param stoppingTemperature The temperature threshold at which the algorithm will terminate.
         * @param maxIterations The maximum number of simulated annealing steps to perform.
         * @param replicationsPerEvaluation The default number of simulation replications to run per point evaluation.
         * @param solutionCache A cache to store evaluated solutions and prevent redundant simulation runs.
         * @param simulationRunCache An optional cache for individual simulation replication data.
         * @param experimentRunParameters Optional parameters defining the simulation run lengths, warmups, etc.
         * @param streamNum the random number stream number; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider, so each solver has its own streams
         * @return A fully configured [SimulatedAnnealing] solver instance.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createSimulatedAnnealingSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            startingPoint: MutableMap<String, Double>? = null,
            temperatureConfiguration: TemperatureConfiguration = TemperatureConfiguration.AutoCalibrate(),
            coolingSchedule: CoolingScheduleIfc = ExponentialCoolingSchedule(defaultInitialTemperature),
            stoppingTemperature: Double = SimulatedAnnealing.defaultStoppingTemperature,
            maxIterations: Int = SimulatedAnnealing.saDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions()
        ): SimulatedAnnealing {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            return assembleSimulatedAnnealing(
                problemDefinition, evaluator, startingPoint, temperatureConfiguration, coolingSchedule,
                stoppingTemperature, maxIterations, replicationsPerEvaluation, streamNum, streamProvider, name
            )
        }

        /**
         * Creates a simulated annealing solver that evaluates with an evaluator the caller supplies, in place of one
         * built from a model builder. This is the form a concurrent run uses for each member, with
         * that member's private evaluator. Every other parameter means what it means in the
         * model-builder form, `createSimulatedAnnealingSolver(problemDefinition, modelBuilder, ...)`, and takes the same default, so both forms give
         * the same solver for the same settings. As there, the temperature configuration defaults to
         * [TemperatureConfiguration.AutoCalibrate].
         *
         * @param problemDefinition the problem to solve; the same problem the evaluator serves
         * @param evaluator the evaluator the solver uses for every evaluation
         * @return a configured simulated annealing solver
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createSimulatedAnnealingSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            startingPoint: MutableMap<String, Double>? = null,
            temperatureConfiguration: TemperatureConfiguration = TemperatureConfiguration.AutoCalibrate(),
            coolingSchedule: CoolingScheduleIfc = ExponentialCoolingSchedule(defaultInitialTemperature),
            stoppingTemperature: Double = SimulatedAnnealing.defaultStoppingTemperature,
            maxIterations: Int = SimulatedAnnealing.saDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null
        ): SimulatedAnnealing = assembleSimulatedAnnealing(
            problemDefinition, evaluator, startingPoint, temperatureConfiguration, coolingSchedule,
            stoppingTemperature, maxIterations, replicationsPerEvaluation, streamNum, streamProvider, name
        )

        /** The one place a simulated annealing solver is put together, for both factory forms and restarts. */
        private fun assembleSimulatedAnnealing(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            startingPoint: MutableMap<String, Double>?,
            temperatureConfiguration: TemperatureConfiguration,
            coolingSchedule: CoolingScheduleIfc,
            stoppingTemperature: Double,
            maxIterations: Int,
            replicationsPerEvaluation: Int,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?
        ): SimulatedAnnealing {
            val solver = SimulatedAnnealing(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                temperatureConfiguration = temperatureConfiguration,
                coolingSchedule = coolingSchedule,
                stoppingTemperature = stoppingTemperature,
                maxIterations = maxIterations,
                replicationsPerEvaluation = replicationsPerEvaluation,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
            if (startingPoint != null) {
                solver.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return solver
        }

        /**
         * Creates a Random Restart solver that utilizes Simulated Annealing for its inner optimization phases.
         * * **Architecture Note on Auto-Calibration:**
         * If [temperatureConfiguration] is set to [TemperatureConfiguration.AutoCalibrate], the inner SA solver
         * will dynamically recalculate a new starting temperature at the beginning of *every single restart*.
         * This ensures the initial temperature is perfectly tuned to the local landscape of each new random starting point.
         *
         * @param problemDefinition The formal definition of the optimization problem.
         * @param modelBuilder The builder responsible for constructing the simulation model.
         * @param maxNumRestarts The total number of macro-iterations (restarts) the outer solver should perform.
         * @param startingPoint An optional [MutableMap] specifying the starting coordinates for the *first* restart.
         * All subsequent restarts will automatically generate random feasible starting points.
         * @param temperatureConfiguration The temperature strategy applied to each inner SA run. Defaults to AutoCalibrate.
         * @param coolingSchedule The cooling strategy applied to each inner SA run.
         * @param stoppingTemperature The stopping threshold for each inner SA run.
         * @param maxIterations The maximum number of SA steps per restart.
         * @param replicationsPerEvaluation The default number of simulation replications to run per evaluation.
         * @param solutionCache A cache to store evaluated solutions across all restarts.
         * @param simulationRunCache An optional cache for individual simulation replication data.
         * @param experimentRunParameters Optional parameters defining the simulation run properties.
         * @param streamNum the random number stream number for the outer random-restart driver; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams for the outer driver; defaults to a fresh RNStreamProvider
         * @param parallelOptions selects and configures parallel evaluation of multi-point requests;
         * mutually exclusive with concurrentRestarts greater than 1
         * @param concurrentRestarts the number of restarts allowed to run at the same time, each on its own
         * worker with private evaluation resources (a fresh solution cache of its own and no
         * simulation run cache: `solutionCache` and `simulationRunCache` serve sequential restarts only;
         * restart k draws its solver-side streams from sub-stream k of them, so restarts are independent) (and its own copy of the cooling schedule);
         * 1 (the default) preserves the sequential behavior
         * @param concurrentOptions stream-block size and optional confirmation stage for concurrent restarts
         * @return A [RandomRestartSolver] wrapping a dynamically configuring [SimulatedAnnealing] inner solver.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRandomRestartSimulatedAnnealingSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            maxNumRestarts: Int = defaultMaxRestarts,
            startingPoint: MutableMap<String, Double>? = null,
            temperatureConfiguration: TemperatureConfiguration = TemperatureConfiguration.AutoCalibrate(),
            coolingSchedule: CoolingScheduleIfc = ExponentialCoolingSchedule(defaultInitialTemperature),
            stoppingTemperature: Double = SimulatedAnnealing.defaultStoppingTemperature,
            maxIterations: Int = SimulatedAnnealing.saDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            concurrentRestarts: Int = 1,
            concurrentOptions: ConcurrentRunOptions = ConcurrentRunOptions()
        ): RandomRestartSolver {

            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                solutionCache = solutionCache,
                simulationRunCache = simulationRunCache,
                experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )

            // Cooling schedules are mutable (the solver writes its calibrated initial
            // temperature into the schedule), so concurrently running restarts must not
            // share one. Library-provided schedules are copied per restart; a custom
            // schedule type cannot be copied generically and is rejected under concurrency.
            // Sequentially, the user's schedule instance is used as-is (historical behavior).
            val scheduleForInnerSolver: () -> CoolingScheduleIfc
            if (concurrentRestarts > 1) {
                require(coolingSchedule.canCopy()) {
                    "Concurrent restarts require a library-provided cooling schedule " +
                            "(exponential, linear, or logarithmic) so each restart can receive its own copy " +
                            "(CoolingScheduleIfc.canCopy). Supply one of those, or use concurrentRestarts = 1 " +
                            "with the custom schedule ${coolingSchedule::class.simpleName}."
                }
                scheduleForInnerSolver = { coolingSchedule.freshCopy()!! }
            } else {
                scheduleForInnerSolver = { coolingSchedule }
            }
            val innerSolverBuilder = { innerEvaluator: EvaluatorIfc, memberStreams: RNStreamProviderIfc?, innerName: String? ->
                assembleSimulatedAnnealing(
                    problemDefinition, innerEvaluator, null, temperatureConfiguration, scheduleForInnerSolver(),
                    stoppingTemperature, maxIterations, replicationsPerEvaluation, 0, memberStreams ?: RNStreamProvider(), innerName
                )
            }

            // streamNum/streamProvider configure the outer random-restart driver (the returned solver);
            // the inner solver keeps its own provider.
            return assembleRandomRestartSolver(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                evaluator = evaluator,
                innerSolverBuilder = innerSolverBuilder,
                maxNumRestarts = maxNumRestarts,
                concurrentRestarts = concurrentRestarts,
                concurrentOptions = concurrentOptions,
                parallelOptions = parallelOptions,
                replicationsPerEvaluation = replicationsPerEvaluation,
                experimentRunParameters = experimentRunParameters,
                startingPoint = startingPoint,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
        }

        /**
         * Creates and configures a cross-entropy optimization algorithm for a given problem definition.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param startingPoint Optional initial coordinates to start the optimization.
         * If left null, the solver will automatically generate a random feasible starting point upon initialization.
         * @param ceSampler The cross-entropy sampler (reference distribution). When null (the default), a [CENormalSampler] is created. The solver attaches the sampler onto its own stream provider.
         * @param maxIterations The maximum number of iterations the algorithm will run. Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise. Defaults to 30.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number for the solver; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams; the cross-entropy sampler draws its stream from this same provider, so the solver and sampler share one provider (distinct streams)
         * @param solutionEqualityChecker decides when two solutions are the same; defaults to [InputsAndConfidenceIntervalEquality]
         * @return An instance of CrossEntropySolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createCrossEntropySolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            ceSampler: CESampler? = null,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = CrossEntropySolver.ceDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): CrossEntropySolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            return assembleCrossEntropySolver(
                problemDefinition, evaluator, ceSampler, startingPoint, maxIterations, replicationsPerEvaluation,
                streamNum, streamProvider, name, solutionEqualityChecker
            )
        }

        /**
         * Creates a cross-entropy solver that evaluates with an evaluator the caller supplies, in place of one
         * built from a model builder. This is the form a concurrent run uses for each member, with
         * that member's private evaluator. Every other parameter means what it means in the
         * model-builder form, `createCrossEntropySolver(problemDefinition, modelBuilder, ...)`, and takes the same default, so both forms give
         * the same solver for the same settings.
         *
         * @param problemDefinition the problem to solve; the same problem the evaluator serves
         * @param evaluator the evaluator the solver uses for every evaluation
         * @return a configured cross-entropy solver
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createCrossEntropySolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            ceSampler: CESampler? = null,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = CrossEntropySolver.ceDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): CrossEntropySolver = assembleCrossEntropySolver(
            problemDefinition, evaluator, ceSampler, startingPoint, maxIterations, replicationsPerEvaluation,
            streamNum, streamProvider, name, solutionEqualityChecker
        )

        /** The one place a cross-entropy solver is put together, for both factory forms and restarts. */
        private fun assembleCrossEntropySolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            ceSampler: CESampler?,
            startingPoint: MutableMap<String, Double>?,
            maxIterations: Int,
            replicationsPerEvaluation: Int,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?,
            solutionEqualityChecker: SolutionEqualityIfc
        ): CrossEntropySolver {
            // The default sampler owns its own provider; CrossEntropySolver attaches whatever sampler it
            // is given onto the solver's provider (on a stream distinct from the solver's base stream).
            val sampler = ceSampler ?: CENormalSampler(problemDefinition)
            val ce = CrossEntropySolver(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                streamNum = streamNum,
                streamProvider = streamProvider,
                ceSampler = sampler,
                maximumIterations = maxIterations,
                replicationsPerEvaluation = replicationsPerEvaluation,
                solutionEqualityChecker = solutionEqualityChecker,
                name = name
            )
            if (startingPoint != null) {
                ce.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return ce
        }

        /**
         * Creates and configures a cross-entropy optimization algorithm for a given problem definition
         * that uses a random restart approach.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param maxNumRestarts The maximum number of restarts to be performed.
         * @param startingPoint An optional starting point. If provided, the FIRST run of the solver will begin here.
         * All subsequent restarts will begin at purely random, auto-generated coordinates
         * @param ceSampler The cross-entropy sampler (reference distribution). When null (the default), a [CENormalSampler] is created. The solver attaches the sampler onto its own stream provider.
         * @param maxIterations The maximum number of iterations the algorithm will run. Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise. Defaults to 30.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number for the outer random-restart driver (the returned solver); 0 (the default) means the next available stream. The inner Cross-Entropy solver and its sampler take distinct streams from the same provider.
         * @param streamProvider the provider of random number streams shared by the inner Cross-Entropy solver, its sampler, and the outer driver; defaults to a fresh RNStreamProvider
         * @param concurrentRestarts the number of restarts allowed to run at the same time, each on its own
         * worker with private evaluation resources (a fresh solution cache of its own and no
         * simulation run cache: `solutionCache` and `simulationRunCache` serve sequential restarts only;
         * restart k draws its solver-side streams from sub-stream k of them, so restarts are independent) and its own inner solver; 1 (the default) preserves the
         * sequential behavior. Must be 1 when [parallelOptions] enables parallel evaluation
         * (see `ParallelEvaluationOptions.canCombineWithConcurrentRestarts`)
         * @param concurrentOptions stream-block size and optional confirmation stage for concurrent restarts
         * @param solutionEqualityChecker decides when two solutions are the same; defaults to [InputsAndConfidenceIntervalEquality]
         * @param ceSamplerFactory builds a sampler for each restart; required in place of [ceSampler] to
         * give concurrent restarts a sampler other than the default, since a sampler holds the state of one run
         * @return An instance of RandomRestartSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRandomRestartCrossEntropySolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            maxNumRestarts: Int = defaultMaxRestarts,
            startingPoint: MutableMap<String, Double>? = null,
            ceSampler: CESampler? = null,
            maxIterations: Int = CrossEntropySolver.ceDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            concurrentRestarts: Int = 1,
            concurrentOptions: ConcurrentRunOptions = ConcurrentRunOptions(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality(),
            ceSamplerFactory: ((ProblemDefinition) -> CESampler)? = null
        ): RandomRestartSolver {
            require(ceSampler == null || ceSamplerFactory == null) {
                "Give either ceSampler or ceSamplerFactory, not both."
            }
            require(ceSampler == null || concurrentRestarts <= 1) {
                "A cross-entropy sampler holds the state of one run, so $concurrentRestarts concurrent restarts " +
                        "cannot share the ceSampler instance given. Supply ceSamplerFactory instead, which " +
                        "builds one sampler for each restart."
            }
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            // Sequential restarts reuse one inner instance, which takes a distinct stream from the shared
            // provider, and the outer driver takes streamNum from the same provider (the historical
            // construction). Each concurrent restart gets its own provider (memberStreams), as
            // SolverFactoryIfc requires since members run on different threads, positioned at the
            // restart's own sub-stream so that restarts draw independent solver streams.
            val innerSolverBuilder = { innerEvaluator: EvaluatorIfc, memberStreams: RNStreamProviderIfc?, innerName: String? ->
                assembleCrossEntropySolver(
                    problemDefinition, innerEvaluator, ceSampler ?: ceSamplerFactory?.invoke(problemDefinition),
                    null, maxIterations, replicationsPerEvaluation,
                    0, memberStreams ?: streamProvider, innerName, solutionEqualityChecker
                )
            }
            return assembleRandomRestartSolver(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                evaluator = evaluator,
                innerSolverBuilder = innerSolverBuilder,
                maxNumRestarts = maxNumRestarts,
                concurrentRestarts = concurrentRestarts,
                concurrentOptions = concurrentOptions,
                parallelOptions = parallelOptions,
                replicationsPerEvaluation = replicationsPerEvaluation,
                experimentRunParameters = experimentRunParameters,
                startingPoint = startingPoint,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
        }

        /**
         * Creates and configures a genetic algorithm solver for a given problem definition.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param populationSize The number of individuals per generation. Defaults to [GeneticAlgorithmSolver.defaultPopulationSize].
         * @param selectionOperator The parent-selection strategy. Defaults to [TournamentSelection].
         * @param crossoverOperator The recombination strategy. Defaults to [BlendCrossover].
         * @param mutationOperator The mutation strategy. When null (the default), a [GaussianMutation] for the problem is created.
         * @param startingPoint Optional initial coordinates seeded into the initial population.
         * If left null, the solver will automatically generate a random feasible population upon initialization.
         * @param maxIterations The maximum number of generations the algorithm will run. Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider, so each solver has its own streams
         * @param solutionEqualityChecker decides when two solutions are the same; defaults to [InputsAndConfidenceIntervalEquality]
         * @return An instance of GeneticAlgorithmSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createGeneticAlgorithmSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            populationSize: Int = GeneticAlgorithmSolver.defaultPopulationSize,
            selectionOperator: SelectionOperatorIfc = TournamentSelection(),
            crossoverOperator: CrossoverOperatorIfc = BlendCrossover(),
            mutationOperator: MutationOperatorIfc? = null,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = GeneticAlgorithmSolver.gaDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): GeneticAlgorithmSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            return assembleGeneticAlgorithmSolver(
                problemDefinition, evaluator, populationSize, selectionOperator, crossoverOperator, mutationOperator,
                startingPoint, maxIterations, replicationsPerEvaluation, streamNum, streamProvider, name,
                solutionEqualityChecker
            )
        }

        /**
         * Creates a genetic algorithm solver that evaluates with an evaluator the caller supplies, in place of one
         * built from a model builder. This is the form a concurrent run uses for each member, with
         * that member's private evaluator. Every other parameter means what it means in the
         * model-builder form, `createGeneticAlgorithmSolver(problemDefinition, modelBuilder, ...)`, and takes the same default, so both forms give
         * the same solver for the same settings. As there, a null mutation operator gives a
         * [GaussianMutation] for the problem.
         *
         * @param problemDefinition the problem to solve; the same problem the evaluator serves
         * @param evaluator the evaluator the solver uses for every evaluation
         * @return a configured genetic algorithm solver
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createGeneticAlgorithmSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            populationSize: Int = GeneticAlgorithmSolver.defaultPopulationSize,
            selectionOperator: SelectionOperatorIfc = TournamentSelection(),
            crossoverOperator: CrossoverOperatorIfc = BlendCrossover(),
            mutationOperator: MutationOperatorIfc? = null,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = GeneticAlgorithmSolver.gaDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): GeneticAlgorithmSolver = assembleGeneticAlgorithmSolver(
            problemDefinition, evaluator, populationSize, selectionOperator, crossoverOperator, mutationOperator,
            startingPoint, maxIterations, replicationsPerEvaluation, streamNum, streamProvider, name,
            solutionEqualityChecker
        )

        /** The one place a genetic algorithm solver is put together, for both factory forms and restarts. */
        private fun assembleGeneticAlgorithmSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            populationSize: Int,
            selectionOperator: SelectionOperatorIfc,
            crossoverOperator: CrossoverOperatorIfc,
            mutationOperator: MutationOperatorIfc?,
            startingPoint: MutableMap<String, Double>?,
            maxIterations: Int,
            replicationsPerEvaluation: Int,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?,
            solutionEqualityChecker: SolutionEqualityIfc
        ): GeneticAlgorithmSolver {
            val solver = GeneticAlgorithmSolver(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                streamNum = streamNum,
                streamProvider = streamProvider,
                populationSize = populationSize,
                selectionOperator = selectionOperator,
                crossoverOperator = crossoverOperator,
                mutationOperator = mutationOperator ?: GaussianMutation(problemDefinition),
                maximumIterations = maxIterations,
                replicationsPerEvaluation = replicationsPerEvaluation,
                solutionEqualityChecker = solutionEqualityChecker,
                name = name
            )
            if (startingPoint != null) {
                solver.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return solver
        }

        /**
         * Creates and configures a genetic algorithm solver for a given problem definition
         * that uses a random restart approach.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param maxNumRestarts The maximum number of restarts to be performed.
         * @param startingPoint An optional starting point. If provided, the FIRST run of the solver will begin here.
         * All subsequent restarts will begin at purely random, auto-generated coordinates.
         * @param populationSize The number of individuals per generation. Defaults to [GeneticAlgorithmSolver.defaultPopulationSize].
         * @param selectionOperator The parent-selection strategy. Defaults to [TournamentSelection].
         * @param crossoverOperator The recombination strategy. Defaults to [BlendCrossover].
         * @param mutationOperator The mutation strategy. When null (the default), a [GaussianMutation] for the problem is created.
         * @param maxIterations The maximum number of generations per restart. Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number for the outer random-restart driver; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams shared by the inner genetic algorithm solver and the outer driver; defaults to a fresh RNStreamProvider
         * @param concurrentRestarts the number of restarts allowed to run at the same time, each on its own
         * worker with private evaluation resources (a fresh solution cache of its own and no
         * simulation run cache: `solutionCache` and `simulationRunCache` serve sequential restarts only;
         * restart k draws its solver-side streams from sub-stream k of them, so restarts are independent) and its own inner solver; 1 (the default) preserves the
         * sequential behavior. Must be 1 when [parallelOptions] enables parallel evaluation
         * (see `ParallelEvaluationOptions.canCombineWithConcurrentRestarts`)
         * @param concurrentOptions stream-block size and optional confirmation stage for concurrent restarts
         * @param solutionEqualityChecker decides when two solutions are the same; defaults to [InputsAndConfidenceIntervalEquality]
         * @return An instance of RandomRestartSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRandomRestartGeneticAlgorithmSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            maxNumRestarts: Int = defaultMaxRestarts,
            startingPoint: MutableMap<String, Double>? = null,
            populationSize: Int = GeneticAlgorithmSolver.defaultPopulationSize,
            selectionOperator: SelectionOperatorIfc = TournamentSelection(),
            crossoverOperator: CrossoverOperatorIfc = BlendCrossover(),
            mutationOperator: MutationOperatorIfc? = null,
            maxIterations: Int = GeneticAlgorithmSolver.gaDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            concurrentRestarts: Int = 1,
            concurrentOptions: ConcurrentRunOptions = ConcurrentRunOptions(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): RandomRestartSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            // Sequential restarts reuse one inner instance, which takes a distinct stream from the shared
            // provider, and the outer driver takes streamNum from the same provider (the historical
            // construction). Each concurrent restart gets its own provider (memberStreams), as
            // SolverFactoryIfc requires since members run on different threads, positioned at the
            // restart's own sub-stream so that restarts draw independent solver streams.
            val innerSolverBuilder = { innerEvaluator: EvaluatorIfc, memberStreams: RNStreamProviderIfc?, innerName: String? ->
                assembleGeneticAlgorithmSolver(
                    problemDefinition, innerEvaluator, populationSize, selectionOperator, crossoverOperator,
                    mutationOperator, null, maxIterations, replicationsPerEvaluation,
                    0, memberStreams ?: streamProvider, innerName, solutionEqualityChecker
                )
            }
            return assembleRandomRestartSolver(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                evaluator = evaluator,
                innerSolverBuilder = innerSolverBuilder,
                maxNumRestarts = maxNumRestarts,
                concurrentRestarts = concurrentRestarts,
                concurrentOptions = concurrentOptions,
                parallelOptions = parallelOptions,
                replicationsPerEvaluation = replicationsPerEvaluation,
                experimentRunParameters = experimentRunParameters,
                startingPoint = startingPoint,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
        }

        /**
         * Creates and configures a global-best particle swarm optimization (PSO) solver for a given
         * problem definition.
         *
         * Note: unlike the other `create*` factories (which default to sequential evaluation), this
         * factory defaults [parallelOptions] to `enabled = true`, because PSO evaluates the whole
         * swarm as one batch each iteration and therefore benefits directly from parallel oracle
         * execution. As with all parallel evaluation, the supplied [modelBuilder] MUST return an
         * independent, freshly built model on each call; pass `ParallelEvaluationOptions()` to force
         * sequential evaluation if that is not the case.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation. Must yield independent models per call when parallel.
         * @param swarmSize The number of particles in the swarm. Defaults to [ParticleSwarmSolver.defaultSwarmSize].
         * @param inertiaSchedule The inertia-weight schedule. When omitted (null), a [LinearDecreasingInertia]
         * whose horizon matches maxIterations is used, so the weight decays across the whole run.
         * @param cognitiveCoefficient The cognitive acceleration coefficient c1. Defaults to [ParticleSwarmSolver.defaultCognitiveCoefficient].
         * @param socialCoefficient The social acceleration coefficient c2. Defaults to [ParticleSwarmSolver.defaultSocialCoefficient].
         * @param boundaryHandler How out-of-range positions are handled. Defaults to [ClampToBounds].
         * @param startingPoint Optional initial coordinates seeded as the first particle.
         * If left null, the whole swarm is scattered over random feasible points upon initialization.
         * @param maxIterations The maximum number of iterations the algorithm will run. Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider, so each solver has its own streams
         * @param velocityInitializer how each particle's first velocity is set; defaults to [ZeroVelocity]
         * @param solutionEqualityChecker decides when two solutions are the same; defaults to [InputsAndConfidenceIntervalEquality]
         * @return An instance of ParticleSwarmSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createParticleSwarmSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            swarmSize: Int = ParticleSwarmSolver.defaultSwarmSize,
            inertiaSchedule: InertiaWeightScheduleIfc? = null,
            cognitiveCoefficient: Double = ParticleSwarmSolver.defaultCognitiveCoefficient,
            socialCoefficient: Double = ParticleSwarmSolver.defaultSocialCoefficient,
            boundaryHandler: BoundaryHandlerIfc = ClampToBounds(),
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = ParticleSwarmSolver.psoDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(enabled = true),
            velocityInitializer: VelocityInitializerIfc = ZeroVelocity(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): ParticleSwarmSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            return assembleParticleSwarmSolver(
                problemDefinition, evaluator, swarmSize, inertiaSchedule, cognitiveCoefficient, socialCoefficient,
                boundaryHandler, startingPoint, maxIterations, replicationsPerEvaluation, streamNum, streamProvider,
                name, velocityInitializer, solutionEqualityChecker
            )
        }

        /**
         * Creates a particle swarm solver that evaluates with an evaluator the caller supplies, in place of one
         * built from a model builder. This is the form a concurrent run uses for each member, with
         * that member's private evaluator. Every other parameter means what it means in the
         * model-builder form, `createParticleSwarmSolver(problemDefinition, modelBuilder, ...)`, and takes the same default, so both forms give
         * the same solver for the same settings. Parallel evaluation belongs to the evaluator: this form
         * evaluates with the evaluator it is given.
         *
         * @param problemDefinition the problem to solve; the same problem the evaluator serves
         * @param evaluator the evaluator the solver uses for every evaluation
         * @return a configured particle swarm solver
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createParticleSwarmSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            swarmSize: Int = ParticleSwarmSolver.defaultSwarmSize,
            inertiaSchedule: InertiaWeightScheduleIfc? = null,
            cognitiveCoefficient: Double = ParticleSwarmSolver.defaultCognitiveCoefficient,
            socialCoefficient: Double = ParticleSwarmSolver.defaultSocialCoefficient,
            boundaryHandler: BoundaryHandlerIfc = ClampToBounds(),
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = ParticleSwarmSolver.psoDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            velocityInitializer: VelocityInitializerIfc = ZeroVelocity(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): ParticleSwarmSolver = assembleParticleSwarmSolver(
            problemDefinition, evaluator, swarmSize, inertiaSchedule, cognitiveCoefficient, socialCoefficient,
            boundaryHandler, startingPoint, maxIterations, replicationsPerEvaluation, streamNum, streamProvider,
            name, velocityInitializer, solutionEqualityChecker
        )

        /** The one place a particle swarm solver is put together, for both factory forms and restarts. */
        private fun assembleParticleSwarmSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            swarmSize: Int,
            inertiaSchedule: InertiaWeightScheduleIfc?,
            cognitiveCoefficient: Double,
            socialCoefficient: Double,
            boundaryHandler: BoundaryHandlerIfc,
            startingPoint: MutableMap<String, Double>?,
            maxIterations: Int,
            replicationsPerEvaluation: Int,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?,
            velocityInitializer: VelocityInitializerIfc,
            solutionEqualityChecker: SolutionEqualityIfc
        ): ParticleSwarmSolver {
            val solver = ParticleSwarmSolver(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                streamNum = streamNum,
                streamProvider = streamProvider,
                swarmSize = swarmSize,
                inertiaSchedule = inertiaSchedule,
                cognitiveCoefficient = cognitiveCoefficient,
                socialCoefficient = socialCoefficient,
                boundaryHandler = boundaryHandler,
                velocityInitializer = velocityInitializer,
                maximumIterations = maxIterations,
                replicationsPerEvaluation = replicationsPerEvaluation,
                solutionEqualityChecker = solutionEqualityChecker,
                name = name
            )
            if (startingPoint != null) {
                solver.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return solver
        }

        /**
         * Creates and configures a global-best particle swarm optimization solver for a given problem
         * definition that uses a random restart approach.
         *
         * As with [createParticleSwarmSolver], [parallelOptions] defaults to `enabled = true`; the
         * supplied [modelBuilder] must yield independent models per call.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation. Must yield independent models per call when parallel.
         * @param maxNumRestarts The maximum number of restarts to be performed.
         * @param startingPoint An optional starting point. If provided, the FIRST run of the solver will begin here.
         * All subsequent restarts will begin at purely random, auto-generated coordinates.
         * @param swarmSize The number of particles in the swarm. Defaults to [ParticleSwarmSolver.defaultSwarmSize].
         * @param inertiaSchedule The inertia-weight schedule. When omitted (null), a [LinearDecreasingInertia]
         * whose horizon matches maxIterations is used, so the weight decays across the whole run.
         * @param cognitiveCoefficient The cognitive acceleration coefficient c1. Defaults to [ParticleSwarmSolver.defaultCognitiveCoefficient].
         * @param socialCoefficient The social acceleration coefficient c2. Defaults to [ParticleSwarmSolver.defaultSocialCoefficient].
         * @param boundaryHandler How out-of-range positions are handled. Defaults to [ClampToBounds].
         * @param maxIterations The maximum number of iterations per restart. Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number for the outer random-restart driver; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams shared by the inner particle swarm solver and the outer driver; defaults to a fresh RNStreamProvider
         * @param concurrentRestarts the number of restarts allowed to run at the same time, each on its own
         * worker with private evaluation resources (a fresh solution cache of its own and no
         * simulation run cache: `solutionCache` and `simulationRunCache` serve sequential restarts only;
         * restart k draws its solver-side streams from sub-stream k of them, so restarts are independent) and its own inner solver; 1 (the default) preserves the
         * sequential behavior. Must be 1 when [parallelOptions] enables parallel evaluation
         * (see `ParallelEvaluationOptions.canCombineWithConcurrentRestarts`)
         * @param concurrentOptions stream-block size and optional confirmation stage for concurrent restarts
         * (parallel evaluation is on by default here, so turn it off to run restarts concurrently)
         * @param velocityInitializer how each particle's first velocity is set; defaults to [ZeroVelocity]
         * @param solutionEqualityChecker decides when two solutions are the same; defaults to [InputsAndConfidenceIntervalEquality]
         * @return An instance of RandomRestartSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRandomRestartParticleSwarmSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            maxNumRestarts: Int = defaultMaxRestarts,
            startingPoint: MutableMap<String, Double>? = null,
            swarmSize: Int = ParticleSwarmSolver.defaultSwarmSize,
            inertiaSchedule: InertiaWeightScheduleIfc? = null,
            cognitiveCoefficient: Double = ParticleSwarmSolver.defaultCognitiveCoefficient,
            socialCoefficient: Double = ParticleSwarmSolver.defaultSocialCoefficient,
            boundaryHandler: BoundaryHandlerIfc = ClampToBounds(),
            maxIterations: Int = ParticleSwarmSolver.psoDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(enabled = true),
            concurrentRestarts: Int = 1,
            concurrentOptions: ConcurrentRunOptions = ConcurrentRunOptions(),
            velocityInitializer: VelocityInitializerIfc = ZeroVelocity(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): RandomRestartSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            // Sequential restarts reuse one inner instance, which takes a distinct stream from the shared
            // provider, and the outer driver takes streamNum from the same provider (the historical
            // construction). Each concurrent restart gets its own provider (memberStreams), as
            // SolverFactoryIfc requires since members run on different threads, positioned at the
            // restart's own sub-stream so that restarts draw independent solver streams.
            val innerSolverBuilder = { innerEvaluator: EvaluatorIfc, memberStreams: RNStreamProviderIfc?, innerName: String? ->
                assembleParticleSwarmSolver(
                    problemDefinition, innerEvaluator, swarmSize, inertiaSchedule, cognitiveCoefficient,
                    socialCoefficient, boundaryHandler, null, maxIterations, replicationsPerEvaluation,
                    0, memberStreams ?: streamProvider, innerName, velocityInitializer,
                    solutionEqualityChecker
                )
            }
            return assembleRandomRestartSolver(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                evaluator = evaluator,
                innerSolverBuilder = innerSolverBuilder,
                maxNumRestarts = maxNumRestarts,
                concurrentRestarts = concurrentRestarts,
                concurrentOptions = concurrentOptions,
                parallelOptions = parallelOptions,
                replicationsPerEvaluation = replicationsPerEvaluation,
                experimentRunParameters = experimentRunParameters,
                startingPoint = startingPoint,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
        }

        /**
         * Creates and configures a Bayesian optimization (BO) solver for a given problem definition.
         *
         * BO is sequential: each iteration evaluates a single point, so [parallelOptions] defaults to
         * sequential evaluation (as with most factories). Enabling parallel evaluation only benefits
         * the initial design batch; if you do, the supplied [modelBuilder] must yield an independent
         * model per call.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param initialDesignSize The number of initial design points. Defaults to [BayesianOptimizationSolver.defaultInitialDesignSize].
         * @param acquisition The acquisition function. Defaults to [ExpectedImprovement].
         * @param startingPoint Optional initial coordinates seeded into the initial design.
         * If left null, the initial design is generated entirely by the design strategy.
         * @param maxIterations The maximum number of BO iterations (after the initial design). Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider, so each solver has its own streams
         * @param surrogate the surrogate model; when null (the default), a [GaussianProcessModel] for the problem
         * @param acquisitionOptimizer how the acquisition function is maximized; defaults to [SampledAcquisitionOptimizer]
         * @param hyperparameterFitter how the surrogate's hyperparameters are fitted; defaults to [FixedHyperparameters]
         * @param initialDesign how the initial design points are chosen; defaults to [LatinHyperCubeDesign]
         * @param incumbentRule how the incumbent is chosen; defaults to [BestPosteriorMeanIncumbent]
         * @return An instance of BayesianOptimizationSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createBayesianOptimizationSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            initialDesignSize: Int = BayesianOptimizationSolver.defaultInitialDesignSize,
            acquisition: AcquisitionFunctionIfc = ExpectedImprovement(),
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = BayesianOptimizationSolver.boDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            surrogate: SurrogateModelIfc? = null,
            acquisitionOptimizer: AcquisitionOptimizerIfc = SampledAcquisitionOptimizer(),
            hyperparameterFitter: HyperparameterFitterIfc = FixedHyperparameters(),
            initialDesign: InitialDesignIfc = LatinHyperCubeDesign(),
            incumbentRule: IncumbentRuleIfc = BestPosteriorMeanIncumbent()
        ): BayesianOptimizationSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            return assembleBayesianOptimizationSolver(
                problemDefinition, evaluator, initialDesignSize, acquisition, startingPoint, maxIterations,
                replicationsPerEvaluation, streamNum, streamProvider, name, surrogate, acquisitionOptimizer,
                hyperparameterFitter, initialDesign, incumbentRule
            )
        }

        /**
         * Creates a Bayesian optimization solver that evaluates with an evaluator the caller supplies, in place of one
         * built from a model builder. This is the form a concurrent run uses for each member, with
         * that member's private evaluator. Every other parameter means what it means in the
         * model-builder form, `createBayesianOptimizationSolver(problemDefinition, modelBuilder, ...)`, and takes the same default, so both forms give
         * the same solver for the same settings.
         *
         * @param problemDefinition the problem to solve; the same problem the evaluator serves
         * @param evaluator the evaluator the solver uses for every evaluation
         * @return a configured Bayesian optimization solver
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createBayesianOptimizationSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            initialDesignSize: Int = BayesianOptimizationSolver.defaultInitialDesignSize,
            acquisition: AcquisitionFunctionIfc = ExpectedImprovement(),
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = BayesianOptimizationSolver.boDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            surrogate: SurrogateModelIfc? = null,
            acquisitionOptimizer: AcquisitionOptimizerIfc = SampledAcquisitionOptimizer(),
            hyperparameterFitter: HyperparameterFitterIfc = FixedHyperparameters(),
            initialDesign: InitialDesignIfc = LatinHyperCubeDesign(),
            incumbentRule: IncumbentRuleIfc = BestPosteriorMeanIncumbent()
        ): BayesianOptimizationSolver = assembleBayesianOptimizationSolver(
            problemDefinition, evaluator, initialDesignSize, acquisition, startingPoint, maxIterations,
            replicationsPerEvaluation, streamNum, streamProvider, name, surrogate, acquisitionOptimizer,
            hyperparameterFitter, initialDesign, incumbentRule
        )

        /** The one place a Bayesian optimization solver is put together, for both factory forms and restarts. */
        private fun assembleBayesianOptimizationSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            initialDesignSize: Int,
            acquisition: AcquisitionFunctionIfc,
            startingPoint: MutableMap<String, Double>?,
            maxIterations: Int,
            replicationsPerEvaluation: Int,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?,
            surrogate: SurrogateModelIfc?,
            acquisitionOptimizer: AcquisitionOptimizerIfc,
            hyperparameterFitter: HyperparameterFitterIfc,
            initialDesign: InitialDesignIfc,
            incumbentRule: IncumbentRuleIfc
        ): BayesianOptimizationSolver {
            val solver = BayesianOptimizationSolver(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                streamNum = streamNum,
                streamProvider = streamProvider,
                surrogate = surrogate ?: GaussianProcessModel(problemDefinition),
                acquisition = acquisition,
                acquisitionOptimizer = acquisitionOptimizer,
                hyperparameterFitter = hyperparameterFitter,
                initialDesign = initialDesign,
                incumbentRule = incumbentRule,
                initialDesignSize = initialDesignSize,
                maximumIterations = maxIterations,
                replicationsPerEvaluation = replicationsPerEvaluation,
                name = name
            )
            if (startingPoint != null) {
                solver.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return solver
        }

        /**
         * Creates and configures a Bayesian optimization solver for a given problem definition that
         * uses a random restart approach.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param maxNumRestarts The maximum number of restarts to be performed.
         * @param startingPoint An optional starting point. If provided, the FIRST run of the solver will seed it
         * into the initial design. All subsequent restarts use purely random initial designs.
         * @param initialDesignSize The number of initial design points per restart. Defaults to [BayesianOptimizationSolver.defaultInitialDesignSize].
         * @param acquisition The acquisition function. Defaults to [ExpectedImprovement].
         * @param maxIterations The maximum number of BO iterations per restart. Defaults to 100.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation to reduce
         * stochastic noise.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number for the outer random-restart driver; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams shared by the inner Bayesian optimization solver and the outer driver; defaults to a fresh RNStreamProvider
         * @param concurrentRestarts the number of restarts allowed to run at the same time, each on its own
         * worker with private evaluation resources (a fresh solution cache of its own and no
         * simulation run cache: `solutionCache` and `simulationRunCache` serve sequential restarts only;
         * restart k draws its solver-side streams from sub-stream k of them, so restarts are independent) and its own inner solver; 1 (the default) preserves the
         * sequential behavior. Must be 1 when [parallelOptions] enables parallel evaluation
         * (see `ParallelEvaluationOptions.canCombineWithConcurrentRestarts`)
         * @param concurrentOptions stream-block size and optional confirmation stage for concurrent restarts
         * @param surrogate the surrogate model; when null (the default), a [GaussianProcessModel] for the problem
         * @param acquisitionOptimizer how the acquisition function is maximized; defaults to [SampledAcquisitionOptimizer]
         * @param hyperparameterFitter how the surrogate's hyperparameters are fitted; defaults to [FixedHyperparameters]
         * @param initialDesign how the initial design points are chosen; defaults to [LatinHyperCubeDesign]
         * @param incumbentRule how the incumbent is chosen; defaults to [BestPosteriorMeanIncumbent]
         * @param surrogateFactory builds a surrogate for each restart; required in place of [surrogate] to give
         * concurrent restarts a surrogate other than the default, since a surrogate holds the state of one run
         * @return An instance of RandomRestartSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRandomRestartBayesianOptimizationSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            maxNumRestarts: Int = defaultMaxRestarts,
            startingPoint: MutableMap<String, Double>? = null,
            initialDesignSize: Int = BayesianOptimizationSolver.defaultInitialDesignSize,
            acquisition: AcquisitionFunctionIfc = ExpectedImprovement(),
            maxIterations: Int = BayesianOptimizationSolver.boDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            concurrentRestarts: Int = 1,
            concurrentOptions: ConcurrentRunOptions = ConcurrentRunOptions(),
            surrogate: SurrogateModelIfc? = null,
            acquisitionOptimizer: AcquisitionOptimizerIfc = SampledAcquisitionOptimizer(),
            hyperparameterFitter: HyperparameterFitterIfc = FixedHyperparameters(),
            initialDesign: InitialDesignIfc = LatinHyperCubeDesign(),
            incumbentRule: IncumbentRuleIfc = BestPosteriorMeanIncumbent(),
            surrogateFactory: ((ProblemDefinition) -> SurrogateModelIfc)? = null
        ): RandomRestartSolver {
            require(surrogate == null || surrogateFactory == null) {
                "Give either surrogate or surrogateFactory, not both."
            }
            require(surrogate == null || concurrentRestarts <= 1) {
                "A surrogate model holds the training data and fitted hyperparameters of one run, so " +
                        "$concurrentRestarts concurrent restarts cannot share the surrogate instance given. " +
                        "Supply surrogateFactory instead, which builds one surrogate for each restart."
            }
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            // Sequential restarts reuse one inner instance, which takes a distinct stream from the shared
            // provider, and the outer driver takes streamNum from the same provider (the historical
            // construction). Each concurrent restart gets its own provider (memberStreams), as
            // SolverFactoryIfc requires since members run on different threads, positioned at the
            // restart's own sub-stream so that restarts draw independent solver streams.
            val innerSolverBuilder = { innerEvaluator: EvaluatorIfc, memberStreams: RNStreamProviderIfc?, innerName: String? ->
                assembleBayesianOptimizationSolver(
                    problemDefinition, innerEvaluator, initialDesignSize, acquisition, null, maxIterations,
                    replicationsPerEvaluation, 0, memberStreams ?: streamProvider, innerName,
                    surrogate ?: surrogateFactory?.invoke(problemDefinition), acquisitionOptimizer,
                    hyperparameterFitter, initialDesign, incumbentRule
                )
            }
            return assembleRandomRestartSolver(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                evaluator = evaluator,
                innerSolverBuilder = innerSolverBuilder,
                maxNumRestarts = maxNumRestarts,
                concurrentRestarts = concurrentRestarts,
                concurrentOptions = concurrentOptions,
                parallelOptions = parallelOptions,
                replicationsPerEvaluation = replicationsPerEvaluation,
                experimentRunParameters = experimentRunParameters,
                startingPoint = startingPoint,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
        }

        /**
         * Creates and configures an Industrial Strength COMPASS (ISC) solver for a given problem
         * definition. ISC is a three-phase discrete-optimization-via-simulation method: a global
         * Niching-GA exploration phase, a local COMPASS phase per niche, and a clean-up
         * ranking-and-selection phase.
         *
         * The single indifference-zone parameter [deltaC] controls the statistical guarantees and
         * follows ISC's graceful-degradation convention: with `deltaC > 0` the clean-up phase runs the
         * Rinott indifference-zone selection and reports a `±δ_C` interval with a correct-selection
         * guarantee (and, with `deltaL > 0`, COMPASS confirms local optimality via Kim's 2005 test);
         * with `deltaC = 0` (the default, inherited from the problem's indifference-zone parameter)
         * the solver still returns a feasible best but the indifference-zone guarantees are dropped.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param deltaC The indifference-zone parameter `δ_C`. Defaults to the problem's indifference-zone
         * parameter; `0.0` selects the degraded mode (no correct-selection guarantee), `> 0` the full guarantees.
         * @param deltaL The COMPASS local-optimality indifference zone `δ_L`. Defaults to [deltaC].
         * @param skipGlobalPhase When true, skip the global Niching-GA phase and run a single COMPASS
         * search from the starting point (the paper's unimodal shortcut). Defaults to false.
         * @param globalBudget An optional replication budget added as a soft transition rule to the global phase.
         * @param startingPoint Optional initial coordinates seeded as ISC's first solution (and first COMPASS
         * seed). If left null, the solver auto-generates a random feasible starting point upon initialization.
         * @param maxIterations The maximum number of orchestration macro-steps. Defaults to 1000.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams shared by the ISC sub-solvers; defaults to a fresh RNStreamProvider
         * @param maxLocalPhaseReplications the most replications one COMPASS local search may use; defaults to
         * `CompassSolver.defaultMaxReplications`
         * @param maxCleanUpReplicationsPerSystem the most replications the clean-up phase may give one candidate;
         * defaults to `CleanUpProcedure.DEFAULT_MAX_REPLICATIONS_PER_SYSTEM`
         * @return An instance of [ISCSolver].
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createISCSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            deltaC: Double = problemDefinition.indifferenceZoneParameter,
            deltaL: Double = deltaC,
            skipGlobalPhase: Boolean = false,
            globalBudget: Int? = null,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = ISCSolver.iscDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            maxLocalPhaseReplications: Int = CompassSolver.defaultMaxReplications,
            maxCleanUpReplicationsPerSystem: Int = CleanUpProcedure.DEFAULT_MAX_REPLICATIONS_PER_SYSTEM
        ): ISCSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            return assembleISCSolver(
                problemDefinition, evaluator, deltaC, deltaL, skipGlobalPhase, globalBudget, startingPoint,
                maxIterations, replicationsPerEvaluation, streamNum, streamProvider, name,
                maxLocalPhaseReplications, maxCleanUpReplicationsPerSystem
            )
        }

        /**
         * Creates an ISC solver that evaluates with an evaluator the caller supplies, in place of one
         * built from a model builder. This is the form a concurrent run uses for each member, with
         * that member's private evaluator. Every other parameter means what it means in the
         * model-builder form, `createISCSolver(problemDefinition, modelBuilder, ...)`, and takes the same default, so both forms give
         * the same solver for the same settings.
         *
         * @param problemDefinition the problem to solve; the same problem the evaluator serves
         * @param evaluator the evaluator the solver uses for every evaluation
         * @return a configured ISC solver
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createISCSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            deltaC: Double = problemDefinition.indifferenceZoneParameter,
            deltaL: Double = deltaC,
            skipGlobalPhase: Boolean = false,
            globalBudget: Int? = null,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = ISCSolver.iscDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            maxLocalPhaseReplications: Int = CompassSolver.defaultMaxReplications,
            maxCleanUpReplicationsPerSystem: Int = CleanUpProcedure.DEFAULT_MAX_REPLICATIONS_PER_SYSTEM
        ): ISCSolver = assembleISCSolver(
            problemDefinition, evaluator, deltaC, deltaL, skipGlobalPhase, globalBudget, startingPoint,
            maxIterations, replicationsPerEvaluation, streamNum, streamProvider, name,
            maxLocalPhaseReplications, maxCleanUpReplicationsPerSystem
        )

        /** The one place an ISC solver is put together, for both factory forms and restarts. */
        private fun assembleISCSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            deltaC: Double,
            deltaL: Double,
            skipGlobalPhase: Boolean,
            globalBudget: Int?,
            startingPoint: MutableMap<String, Double>?,
            maxIterations: Int,
            replicationsPerEvaluation: Int,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?,
            maxLocalPhaseReplications: Int,
            maxCleanUpReplicationsPerSystem: Int
        ): ISCSolver {
            val solver = ISCSolver(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                streamNum = streamNum,
                streamProvider = streamProvider,
                replicationsPerEvaluation = replicationsPerEvaluation,
                deltaC = deltaC,
                deltaL = deltaL,
                skipGlobalPhase = skipGlobalPhase,
                globalBudget = globalBudget,
                maximumIterations = maxIterations,
                maxLocalPhaseReplications = maxLocalPhaseReplications,
                maxCleanUpReplicationsPerSystem = maxCleanUpReplicationsPerSystem,
                name = name
            )
            if (startingPoint != null) {
                solver.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return solver
        }

        /**
         * Creates and configures an Industrial Strength COMPASS (ISC) solver that uses a random
         * restart approach, mirroring the other algorithms' random-restart factories.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param maxNumRestarts The maximum number of restarts to be performed.
         * @param deltaC The indifference-zone parameter `δ_C`. Defaults to the problem's indifference-zone parameter.
         * @param deltaL The COMPASS local-optimality indifference zone `δ_L`. Defaults to [deltaC].
         * @param skipGlobalPhase When true, each restart runs a single COMPASS search (unimodal shortcut). Defaults to false.
         * @param globalBudget An optional replication budget added as a soft transition rule to the global phase.
         * @param startingPoint Optional initial coordinates fed to the first restart's ISC search (its first
         * solution and first COMPASS seed); later restarts begin at random feasible points. If left null,
         * every restart auto-generates a random feasible starting point.
         * @param maxIterations The maximum number of orchestration macro-steps per restart. Defaults to 1000.
         * @param replicationsPerEvaluation The number of replications to use during each evaluation.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number for the outer random-restart driver; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams shared by the inner ISC solver and the outer driver; defaults to a fresh RNStreamProvider
         * @param concurrentRestarts the number of restarts allowed to run at the same time, each on its own
         * worker with private evaluation resources (a fresh solution cache of its own and no
         * simulation run cache: `solutionCache` and `simulationRunCache` serve sequential restarts only;
         * restart k draws its solver-side streams from sub-stream k of them, so restarts are independent) and its own inner solver; 1 (the default) preserves the
         * sequential behavior. Must be 1 when [parallelOptions] enables parallel evaluation
         * (see `ParallelEvaluationOptions.canCombineWithConcurrentRestarts`)
         * @param concurrentOptions stream-block size and optional confirmation stage for concurrent restarts
         * @param maxLocalPhaseReplications the most replications one COMPASS local search may use; defaults to
         * `CompassSolver.defaultMaxReplications`
         * @param maxCleanUpReplicationsPerSystem the most replications the clean-up phase may give one candidate;
         * defaults to `CleanUpProcedure.DEFAULT_MAX_REPLICATIONS_PER_SYSTEM`
         * @return An instance of [RandomRestartSolver] wrapping an [ISCSolver].
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRandomRestartISCSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            maxNumRestarts: Int = defaultMaxRestarts,
            deltaC: Double = problemDefinition.indifferenceZoneParameter,
            deltaL: Double = deltaC,
            skipGlobalPhase: Boolean = false,
            globalBudget: Int? = null,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = ISCSolver.iscDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            concurrentRestarts: Int = 1,
            concurrentOptions: ConcurrentRunOptions = ConcurrentRunOptions(),
            maxLocalPhaseReplications: Int = CompassSolver.defaultMaxReplications,
            maxCleanUpReplicationsPerSystem: Int = CleanUpProcedure.DEFAULT_MAX_REPLICATIONS_PER_SYSTEM
        ): RandomRestartSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            // Sequential restarts reuse one inner instance, which takes a distinct stream from the shared
            // provider, and the outer driver takes streamNum from the same provider (the historical
            // construction). Each concurrent restart gets its own provider (memberStreams), as
            // SolverFactoryIfc requires since members run on different threads, positioned at the
            // restart's own sub-stream so that restarts draw independent solver streams.
            val innerSolverBuilder = { innerEvaluator: EvaluatorIfc, memberStreams: RNStreamProviderIfc?, innerName: String? ->
                assembleISCSolver(
                    problemDefinition, innerEvaluator, deltaC, deltaL, skipGlobalPhase, globalBudget, null,
                    maxIterations, replicationsPerEvaluation, 0, memberStreams ?: streamProvider,
                    innerName, maxLocalPhaseReplications, maxCleanUpReplicationsPerSystem
                )
            }
            return assembleRandomRestartSolver(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                evaluator = evaluator,
                innerSolverBuilder = innerSolverBuilder,
                maxNumRestarts = maxNumRestarts,
                concurrentRestarts = concurrentRestarts,
                concurrentOptions = concurrentOptions,
                parallelOptions = parallelOptions,
                replicationsPerEvaluation = replicationsPerEvaluation,
                experimentRunParameters = experimentRunParameters,
                startingPoint = startingPoint,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
        }

        /**
         * Creates and configures an R-SPLINE optimization algorithm for a given problem definition.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param initialNumReps The initial number of replications to use during each evaluation. Defaults to defaultInitialSampleSize.
         * @param sampleSizeGrowthRate The growth rate of the sample size as the solver progresses. Defaults to defaultSampleSizeGrowthRate.
         * @param maxNumReplications The maximum number of replications by growth rate. Defaults to defaultMaxNumReplications.
         * @param startingPoint Optional initial coordinates to start the optimization.
         * If left null, the solver will automatically generate a random feasible starting point upon initialization.
         * @param maxIterations The maximum number of iterations the algorithm will run. Defaults to 100.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider, so each solver has its own streams
         * @param solutionEqualityChecker decides when two solutions are the same; defaults to [InputsAndConfidenceIntervalEquality]
         * @return An instance of RSplineSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRSplineSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            initialNumReps: Int = defaultInitialSampleSize,
            sampleSizeGrowthRate: Double = defaultReplicationGrowthRate,
            maxNumReplications: Int = defaultMaxNumReplications,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = RSplineSolver.rSplineDefaultMaxIterations,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): RSplineSolver {
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            return assembleRSplineSolver(
                problemDefinition, evaluator, initialNumReps, sampleSizeGrowthRate, maxNumReplications, startingPoint,
                maxIterations, streamNum, streamProvider, name, solutionEqualityChecker
            )
        }

        /**
         * Creates an R-SPLINE solver that evaluates with an evaluator the caller supplies, in place of one
         * built from a model builder. This is the form a concurrent run uses for each member, with
         * that member's private evaluator. Every other parameter means what it means in the
         * model-builder form, `createRSplineSolver(problemDefinition, modelBuilder, ...)`, and takes the same default, so both forms give
         * the same solver for the same settings.
         *
         * @param problemDefinition the problem to solve; the same problem the evaluator serves
         * @param evaluator the evaluator the solver uses for every evaluation
         * @return a configured R-SPLINE solver
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRSplineSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            initialNumReps: Int = defaultInitialSampleSize,
            sampleSizeGrowthRate: Double = defaultReplicationGrowthRate,
            maxNumReplications: Int = defaultMaxNumReplications,
            startingPoint: MutableMap<String, Double>? = null,
            maxIterations: Int = RSplineSolver.rSplineDefaultMaxIterations,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): RSplineSolver = assembleRSplineSolver(
            problemDefinition, evaluator, initialNumReps, sampleSizeGrowthRate, maxNumReplications, startingPoint,
            maxIterations, streamNum, streamProvider, name, solutionEqualityChecker
        )

        /** The one place an R-SPLINE solver is put together, for both factory forms and restarts. */
        private fun assembleRSplineSolver(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            initialNumReps: Int,
            sampleSizeGrowthRate: Double,
            maxNumReplications: Int,
            startingPoint: MutableMap<String, Double>?,
            maxIterations: Int,
            streamNum: Int,
            streamProvider: RNStreamProviderIfc,
            name: String?,
            solutionEqualityChecker: SolutionEqualityIfc
        ): RSplineSolver {
            val solver = RSplineSolver(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                maximumIterations = maxIterations,
                initialNumReps = initialNumReps,
                sampleSizeGrowthRate = sampleSizeGrowthRate,
                maxNumReplications = maxNumReplications,
                solutionEqualityChecker = solutionEqualityChecker,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
            if (startingPoint != null) {
                solver.startingPoint = problemDefinition.toInputMap(startingPoint)
            }
            return solver
        }

        /**
         * Creates and configures an R-SPLINE optimization algorithm for a given problem definition
         * that uses a random restart approach.
         *
         * @param problemDefinition The definition of the optimization problem, including constraints and objectives.
         * @param modelBuilder The model builder interface used to create models for evaluation.
         * @param maxNumRestarts The maximum number of restarts to be performed.
         * @param startingPoint An optional starting point. If provided, the FIRST run of the solver will begin here.
         * All subsequent restarts will begin at purely random, auto-generated coordinates
         * @param initialNumReps The initial number of replications to use during each evaluation. Defaults to defaultInitialSampleSize.
         * @param sampleSizeGrowthRate The growth rate of the sample size as the solver progresses. Defaults to defaultSampleSizeGrowthRate.
         * @param maxNumReplications The maximum number of replications by growth rate. Defaults to defaultMaxNumReplications.
         * @param maxIterations The maximum number of iterations the algorithm will run. Defaults to 100.
         * @param replicationsPerEvaluation not used: R-SPLINE takes its replications from its growth schedule
         * (initialNumReps, sampleSizeGrowthRate and maxNumReplications). Any value but the default is refused.
         * @param solutionCache Specifies if the evaluator uses a solution cache. By default, this is [MemorySolutionCache].
         * @param simulationRunCache Specifies if the simulation oracle will use a SimulationRunCache. The default
         * is null (no cache).
         * @param experimentRunParameters the run parameters to apply to the model during the building process
         * @param streamNum the random number stream number for the outer random-restart driver; 0 (the default) means the next available stream
         * @param streamProvider the provider of random number streams for the outer driver; defaults to a fresh RNStreamProvider
         * @param concurrentRestarts the number of restarts allowed to run at the same time, each on its own
         * worker with private evaluation resources (a fresh solution cache of its own and no
         * simulation run cache: `solutionCache` and `simulationRunCache` serve sequential restarts only;
         * restart k draws its solver-side streams from sub-stream k of them, so restarts are independent) and its own inner solver; 1 (the default) preserves the
         * sequential behavior. Must be 1 when [parallelOptions] enables parallel evaluation
         * (see `ParallelEvaluationOptions.canCombineWithConcurrentRestarts`)
         * @param concurrentOptions stream-block size and optional confirmation stage for concurrent restarts
         * @param solutionEqualityChecker decides when two solutions are the same; defaults to [InputsAndConfidenceIntervalEquality]
         * @return An instance of RandomRestartSolver that encapsulates the optimization process and results.
         */
        @Suppress("unused")
        @JvmStatic
        @JvmOverloads
        fun createRandomRestartRSplineSolver(
            problemDefinition: ProblemDefinition,
            modelBuilder: ModelBuilderIfc,
            maxNumRestarts: Int = defaultMaxRestarts,
            startingPoint: MutableMap<String, Double>? = null,
            initialNumReps: Int = defaultInitialSampleSize,
            sampleSizeGrowthRate: Double = defaultReplicationGrowthRate,
            maxNumReplications: Int = defaultMaxNumReplications,
            maxIterations: Int = RSplineSolver.rSplineDefaultMaxIterations,
            replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
            solutionCache: SolutionCacheIfc = MemorySolutionCache(),
            simulationRunCache: SimulationRunCacheIfc? = null,
            experimentRunParameters: ExperimentRunParametersIfc? = null,
            streamNum: Int = 0,
            streamProvider: RNStreamProviderIfc = RNStreamProvider(),
            name: String? = null,
            parallelOptions: ParallelEvaluationOptions = ParallelEvaluationOptions(),
            concurrentRestarts: Int = 1,
            concurrentOptions: ConcurrentRunOptions = ConcurrentRunOptions(),
            solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()
        ): RandomRestartSolver {
            require(replicationsPerEvaluation == defaultReplicationsPerEvaluation) {
                "R-SPLINE takes its replications from its growth schedule (initialNumReps, sampleSizeGrowthRate " +
                        "and maxNumReplications), so replicationsPerEvaluation must be left at its default " +
                        "($defaultReplicationsPerEvaluation); it was $replicationsPerEvaluation."
            }
            val evaluator = Evaluator.createProblemEvaluator(
                problemDefinition = problemDefinition, modelBuilder = modelBuilder, solutionCache = solutionCache,
                simulationRunCache = simulationRunCache, experimentRunParameters = experimentRunParameters,
                parallelOptions = parallelOptions
            )
            // The inner solver has a provider of its own: a fresh one sequentially, and concurrently one
            // positioned at its restart's sub-stream; streamNum and streamProvider configure the outer
            // random-restart driver (the returned solver).
            val innerSolverBuilder = { innerEvaluator: EvaluatorIfc, memberStreams: RNStreamProviderIfc?, innerName: String? ->
                assembleRSplineSolver(
                    problemDefinition, innerEvaluator, initialNumReps, sampleSizeGrowthRate, maxNumReplications, null,
                    maxIterations, 0, memberStreams ?: RNStreamProvider(), innerName, solutionEqualityChecker
                )
            }
            return assembleRandomRestartSolver(
                problemDefinition = problemDefinition,
                modelBuilder = modelBuilder,
                evaluator = evaluator,
                innerSolverBuilder = innerSolverBuilder,
                maxNumRestarts = maxNumRestarts,
                concurrentRestarts = concurrentRestarts,
                concurrentOptions = concurrentOptions,
                parallelOptions = parallelOptions,
                replicationsPerEvaluation = replicationsPerEvaluation,
                experimentRunParameters = experimentRunParameters,
                startingPoint = startingPoint,
                streamNum = streamNum,
                streamProvider = streamProvider,
                name = name
            )
        }
    }

}
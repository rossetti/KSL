package ksl.simopt.solvers.algorithms

import ksl.simopt.solvers.SolverAlgorithm
import ksl.simopt.evaluator.EvaluationRequest
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.SolutionScorer
import ksl.simopt.evaluator.InputsAndConfidenceIntervalEquality
import ksl.simopt.evaluator.ModelInputs
import ksl.simopt.evaluator.SolutionChecker
import ksl.simopt.evaluator.SolutionEqualityIfc
import ksl.simopt.problem.InputMap
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.FixedReplicationsPerEvaluation
import ksl.simopt.solvers.ReplicationPerEvaluationIfc
import ksl.utilities.random.rng.RNStreamProvider
import ksl.utilities.random.rng.RNStreamProviderIfc
import kotlin.math.exp

//TODO default initial temperature

/**
 * A class that implements the simulated annealing optimization algorithm for solving stochastic or deterministic problems.
 * Simulated annealing is an iterative optimization method inspired by the physical process of annealing in metallurgy.
 * It uses a probabilistic approach to escape local optima by accepting worse solutions with a certain probability, which decreases
 * over time according to a cooling schedule.
 *
 * @constructor
 * Constructs a SimulatedAnnealing solver with the specified parameters.
 *
 * @param problemDefinition the problem being solved
 * @param evaluator The evaluator responsible for calculating the objective function value of a solution.
 *                  It must implement the [EvaluatorIfc] interface.
 * @param initialTemperature The starting temperature for the simulated annealing algorithm. Must be greater than 0.0.
 * @param coolingSchedule the cooling schedule for the annealing process
 * @param stoppingTemperature the temperature used to stop the annealing process. If the current temperature goes
 * below this temperature, the search process stops.
 * @param maximumIterations the maximum number of iterations permitted for the search process
 * @param replicationsPerEvaluation An instance of `ReplicationPerEvaluationIfc`
 * defining the strategy for determining the number of replications per evaluation.
 * @param streamNum the random number stream number, defaults to 0, which means the next stream
 * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider,
 * so the solver has its own streams
 * @param name An optional name for this solver instance.
 *
 */
class SimulatedAnnealing @JvmOverloads constructor(
    problemDefinition: ProblemDefinition,
    evaluator: EvaluatorIfc,
    val temperatureConfiguration: TemperatureConfiguration = TemperatureConfiguration.Fixed(defaultInitialTemperature),
    var coolingSchedule: CoolingScheduleIfc = ExponentialCoolingSchedule(defaultInitialTemperature),
    stoppingTemperature: Double = defaultStoppingTemperature,
    maximumIterations: Int = saDefaultMaxIterations,
    replicationsPerEvaluation: ReplicationPerEvaluationIfc,
    streamNum: Int = 0,
    streamProvider: RNStreamProviderIfc = RNStreamProvider(),
    name: String? = null
) : StochasticSolver(problemDefinition, evaluator, maximumIterations, replicationsPerEvaluation, streamNum, streamProvider, name) {

    /** [SolverAlgorithm.SIMULATED_ANNEALING] */
    override val algorithm: SolverAlgorithm?
        get() = SolverAlgorithm.SIMULATED_ANNEALING

    init {
        require(stoppingTemperature.isFinite()) {"The stopping temperature must be finite."}
        require(stoppingTemperature > 0.0) { "The stopping temperature must be positive" }
    }

    /**
     *  Changing the initial temperature will also change it for the associated cooling schedule.
     */
    var initialTemperature: Double = defaultInitialTemperature
        set(value) {
            require(value > 0.0) { "The initial temperature must be positive" }
            field = value
            coolingSchedule.initialTemperature = value
        }

    /**
     * Represents the temperature threshold at which the simulated annealing algorithm will stop iterating.
     * The stopping temperature serves as a termination criterion, ensuring the optimization process concludes
     * when the system has sufficiently cooled. The target temperature below which the optimization process should stop.
     *  Must be greater than 0.0.
     *
     * This value must always be positive. An exception will be thrown if a non-positive temperature is set.
     *
     * @throws IllegalArgumentException if a value less than or equal to 0.0 is assigned.
     */
    var stoppingTemperature: Double = stoppingTemperature
        set(value) {
            require(value > 0.0) { "The final temperature must be positive" }
            field = value
        }

    /**
     * Represents the current temperature in the simulated annealing process.
     * It is initialized to the value of `initialTemperature` and dynamically
     * updated during each iteration of the algorithm based on the cooling schedule.
     *
     * The temperature is used to control the probability of accepting worse solutions
     * as the optimization progresses. A higher temperature allows more flexibility
     * in solution acceptance, promoting exploration, while a lower temperature
     * emphasizes exploitation.
     *
     * This property is private-set, meaning it can only be modified internally
     * within the class, ensuring controlled updates adhering to the optimization logic.
     */
    var currentTemperature = initialTemperature
        private set

    /**
     * Tracks the last computed acceptance probability in the simulated annealing process.
     *
     * This value represents the probability of accepting a new solution during the most recent
     * iteration of the algorithm, based on the current temperature and the difference in cost
     * between the current and new solutions. It is initially set to 1.0 and is updated internally
     * during each iteration.
     *
     * The property is immutable from outside the class to ensure the integrity of the algorithm's
     * state. It serves as a diagnostic tool for understanding the behavior of the acceptance
     * step in the optimization process.
     */
    var lastAcceptanceProbability = 1.0
        private set

    /**
     * Represents the difference in cost between the current solution and a potential new solution
     * in the simulated annealing process. This value directly influences the acceptance probability
     * of new solutions as the algorithm progresses.
     *
     * The value is initialized to `Double.NaN` and updated during the computation of the algorithm.
     * It can only be modified internally within the containing class to ensure controlled updates with
     * calculated values.
     */
    var costDifference: Double = Double.NaN
        private set

    /**
     * Secondary constructor for the SimulatedAnnealing class. This constructor provides a simplified way
     * to initialize the Simulated Annealing algorithm with configurable parameters, while delegating
     * certain default parameters to their respective values or functional objects.
     *
     * @param problemDefinition the problem being solved
     * @param evaluator An implementation of the EvaluatorIfc interface, used to evaluate candidate solutions.
     * @param initialTemperature The starting temperature for the simulated annealing process. Must be a positive value.
     * @param coolingSchedule Defines the cooling mechanism to reduce the temperature during the iteration process.
     * Defaults to an ExponentialCoolingSchedule with the specified initialTemperature.
     * @param stoppingTemperature The temperature at which the simulated annealing process stops. Defaults to 0.001.
     * @param maxIterations The maximum number of iterations for the simulated annealing process. Defaults to a predefined constant.
     * @param replicationsPerEvaluation The number of replications to be performed for each evaluation of the objective function.
     * Ensures robustness in the evaluation process.
     * @param streamNum The stream number used for managing random number generation streams. Defaults to 0.
     * @param streamProvider Provides the random number generator streams. Defaults to a fresh RNStreamProvider, so the solver has its own streams.
     * @param name An optional name for the simulated annealing process, useful for identification or debugging. Defaults to null.
     */
    @JvmOverloads
    constructor(
        problemDefinition : ProblemDefinition,
        evaluator: EvaluatorIfc,
        temperatureConfiguration: TemperatureConfiguration = TemperatureConfiguration.Fixed(defaultInitialTemperature),
        coolingSchedule: CoolingScheduleIfc = ExponentialCoolingSchedule(defaultInitialTemperature),
        stoppingTemperature: Double = defaultStoppingTemperature,
        maxIterations: Int = saDefaultMaxIterations,
        replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
        streamNum: Int = 0,
        streamProvider: RNStreamProviderIfc = RNStreamProvider(),
        name: String? = null
    ) : this(
        problemDefinition = problemDefinition,
        evaluator = evaluator,
        temperatureConfiguration = temperatureConfiguration,
        coolingSchedule = coolingSchedule,
        stoppingTemperature = stoppingTemperature,
        maximumIterations = maxIterations,
        replicationsPerEvaluation = FixedReplicationsPerEvaluation(replicationsPerEvaluation),
        streamNum, streamProvider, name = name
    )

    /**
     * Calculates the probability of accepting a new solution in the simulated annealing algorithm.
     * The probability is determined based on the difference in cost between the current and new solutions,
     * as well as the current temperature of the system.
     *
     * @param costDifference The difference in cost between the current solution and the new solution.
     *                       A positive value indicates the new solution is worse, and a negative value indicates it is better.
     * @param temperature The current temperature in the simulated annealing process. Must be greater than zero.
     * @return The acceptance probability, which is a value between 0.0 and 1.0. A higher probability indicates a greater likelihood of accepting the new solution.
     *         If `costDifference` is less than or equal to 0, the probability is 1.0. Otherwise, it is calculated as `exp(-costDifference / temperature)`.
     * @throws IllegalArgumentException If the `temperature` is not positive.
     */
    fun acceptanceProbability(costDifference: Double, temperature: Double) : Double {
        require(temperature > 0.0) { "The temperature must be positive" }
        return if (costDifference <= 0.0) {
            1.0
        } else {
            exp(-costDifference / temperature)
        }
    }

    val solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality()

    /**
     *  Used to check if the last set of solutions that were captured
     *  are the same.
     */
    val solutionChecker: SolutionChecker = SolutionChecker(solutionEqualityChecker,
        defaultNoImproveThresholdForSA)

    override fun initializeIterations() {
        solutionChecker.clear()
        // 1. This evaluates the starting point and sets currentSolution and myInitialSolution
        super.initializeIterations()

        // 2. Resolve the initial temperature based on the configuration
        initialTemperature = when (val config = temperatureConfiguration) {
            is TemperatureConfiguration.Fixed -> config.temperature
            is TemperatureConfiguration.AutoCalibrate -> {
                logger.debug { "Solver: $name : Auto-calibrating initial temperature..." }
                calibrateTemperature(config.targetProbability, config.sampleSize)
            }
        }
        currentTemperature = initialTemperature

        require(currentTemperature > stoppingTemperature) {
            "Solver: $name : initial temperature ($currentTemperature) must be strictly greater " +
                    "than the stopping temperature ($stoppingTemperature). Otherwise, the annealing process cannot occur."
        }
        // The calibration walk (when configured) is pre-search work on this evaluator;
        // begin the annealing search's penalty ramp fresh.
        evaluator.resetEvaluationClock()
        lastAcceptanceProbability = 1.0
        costDifference = Double.NaN
        logger.trace { "Solver: $name : initialized with temperature $currentTemperature" }
    }

    /**
     * Executes a brief random walk to estimate the objective function landscape and calculate
     * an appropriate starting temperature. The walk's geometry never depends on the evaluated
     * objective values, so the full path is generated first and then evaluated with a single
     * multi-point request; an evaluator backed by a parallel simulation oracle therefore
     * evaluates the walk concurrently. Because this uses `requestEvaluations()`, all
     * evaluations count toward the solver's `numOracleCalls`. A revisited point (possible when
     * inputs are discrete) is requested once and its solution reused for each visit, so the
     * oracle-call count can be slightly lower than the sequential walk's; with the default
     * solution cache the executed replications are identical.
     */
    private fun calibrateTemperature(targetAcceptanceProbability: Double, sampleSize: Int): Double {
        // Use the evaluated baseline established by super.initializeIterations()
        val startSolution = currentSolution
        val chain = InitialTemperatureEstimator.generateWalkPath(
            start = startSolution.inputMap,
            steps = sampleSize,
            rnStream = rnStream
        ) { point, stream -> generateNeighbor(point, stream) }
        // Everything after the (already evaluated) starting point goes into one batched
        // request; the linked set dedupes revisits while preserving the walk's tape order.
        val pointsToEvaluate: Set<InputMap> = LinkedHashSet(chain.subList(1, chain.size))
        val solutions = requestEvaluations(pointsToEvaluate)
        val byInput = InitialTemperatureEstimator.solutionsByInput(solutions)
        // The already-evaluated baseline serves as the starting point's solution.
        byInput[startSolution.inputMap] = startSolution
        val estimatedTemp = InitialTemperatureEstimator.estimateFromChain(
            chain, byInput, targetAcceptanceProbability, scorerNow
        )

        // Reset the tracker's current solution back to the true initial point so the optimization
        // starts exactly where the user intended, rather than where the random walk ended.
        currentSolution = myInitialSolution

        if (estimatedTemp == null) {
            logger.warn { "Solver: $name : Calibration found no worsening moves. Falling back to default temperature $defaultInitialTemperature." }
            return defaultInitialTemperature
        }

        logger.debug { "Solver: $name : Calibration complete. Estimated Initial Temperature: $estimatedTemp" }
        return estimatedTemp
    }

    override fun mainIteration() {
        // generate a random neighbor of the current solution
        val nextPoint = nextPoint()
        // evaluate the point to get the next solution
        val nextSolution = requestEvaluation(nextPoint)
        // calculate the cost difference
        // Judged at a common evaluation number: with a dynamic penalty the two solutions carry
        // different clocks, and here the SIZE of the difference sets the acceptance probability,
        // so a clock-inflated difference would make acceptance exponentially unlikely rather
        // than merely getting the sign wrong.
        costDifference = penalizedDifference(nextSolution, currentSolution)
        // if the cost difference is negative, it is automatically an acceptance
        if (costDifference < 0.0) {
            // no need to generate a random variate
            currentSolution = nextSolution
            lastAcceptanceProbability = 1.0
            logger.trace { "Solver: $name : solution improved to $nextSolution" }
        } else {
            // decide whether an increased cost should be accepted
            val u = rnStream.randU01()
            lastAcceptanceProbability = acceptanceProbability(costDifference, currentTemperature)
            if (u < lastAcceptanceProbability) {
                currentSolution = nextSolution
                logger.trace { "Solver: $name : non-improving solution was accepted: $nextSolution" }
            } else {
                // stay at the current solution
                logger.trace { "Solver: $name : rejected solution $nextSolution" }
            }
        }
        // update the current temperature based on the cooling schedule
        currentTemperature = coolingSchedule.nextTemperature(iterationCounter)
        // capture the last solution
        solutionChecker.captureSolution(currentSolution)
    }

    override fun isStoppingCriteriaSatisfied(): Boolean {
        // The fallback (temperature-frozen OR no-improvement) applies ONLY when no
        // solutionQualityEvaluator is set. The parentheses are essential: Kotlin's elvis
        // (?:) binds tighter than ||, so without them `a ?: b || c` parses as
        // `(a ?: b) || c`, leaking the no-improvement check past a set quality evaluator
        // (e.g. a replication-budget criterion) and stopping the search early.
        return solutionQualityEvaluator?.isStoppingCriteriaReached(this) ?:
            (checkTemperature() || solutionChecker.checkSolutions())
    }

    private fun checkTemperature() : Boolean {
        return currentTemperature < stoppingTemperature
    }

    override fun toString(): String {
        return """
        SimulatedAnnealing(
            temperatureConfiguration = ${temperatureConfigurationDisplay()},
            coolingSchedule = ${coolingSchedule::class.simpleName},
            initialTemperature = $initialTemperature,
            stoppingTemperature = $stoppingTemperature,
            solutionEqualityChecker = ${solutionEqualityChecker::class.simpleName},
            base = ${super.toString().prependIndent("    ").trimStart()}
        )
    """.trimIndent()
    }

    override val configurationProperties: Map<String, String>
        get() = super.configurationProperties + linkedMapOf(
            "temperatureConfiguration" to temperatureConfigurationDisplay(),
            "coolingSchedule" to (coolingSchedule::class.simpleName ?: ""),
            "initialTemperature" to initialTemperature.toString(),
            "stoppingTemperature" to stoppingTemperature.toString(),
            "solutionEqualityChecker" to (solutionEqualityChecker::class.simpleName ?: "")
        )

    /** Shared rendering helper for both [toString] and
     *  [configurationProperties] so the two surfaces never drift. */
    private fun temperatureConfigurationDisplay(): String =
        when (val c = temperatureConfiguration) {
            is TemperatureConfiguration.Fixed ->
                "Fixed(temperature=${c.temperature})"
            is TemperatureConfiguration.AutoCalibrate ->
                "AutoCalibrate(targetProb=${c.targetProbability}, samples=${c.sampleSize})"
        }

    companion object {


        /**
         *  The maximum number of iterations permitted for the main loop for the simulated annealing.
         *  This must be greater than 0.
         */
        @JvmStatic
        var saDefaultMaxIterations: Int = 100
            set(value) {
                require(value >= 1) { "The default simulated annealing maximum number of iterations must be >= 1" }
                field = value
            }

        /**
         *  The default initial temperature for the annealing process. The default value is 1000.0
         */
        @JvmStatic
        var defaultInitialTemperature = 1000.0
            set(value) {
                require(value.isFinite()) {"The default initial temperature must be finite."}
                require(value > 0.0) { "The default initial temperature must be positive" }
                field = value
            }

        /**
         * The default cooling rate used during the annealing process. The default value is 0.95.
         */
        @JvmStatic
        var defaultCoolingRate = 0.95
            set(value) {
                require(value > 0.0 && value < 1.0) { "The cooling rate must be in (0,1)" }
                field = value
            }

        /**
         * The default temperature used to stop the annealing process. If the current temperature goes
         *  * below this temperature, the search process stops. The default value is 0.001.
         */
        @JvmStatic
        var defaultStoppingTemperature = 0.001
            set(value) {
                require(value.isFinite()) {"The default stopping temperature must be finite."}
                require(value > 0.0) { "The default stopping temperature must be positive" }
                field = value
            }

        /**
         * This value is used as the default termination threshold for the largest number of iterations, during which no
         * improvement of the best function value is found. By default, set to 5.
         */
        @JvmStatic
        var defaultNoImproveThresholdForSA: Int = 5
            set(value) {
                require(value > 0) { "The default no improvement threshold must be greater than 0" }
                field = value
            }

        /**
         * Estimates a sensible initial temperature by executing an unbiased random walk
         * over the objective function landscape and measuring the average cost increase.
         *
         * The walk's geometry never depends on the evaluated objective values, so the full
         * path is generated first and then evaluated with a single multi-point request; an
         * evaluator backed by a parallel simulation oracle therefore evaluates the walk
         * concurrently. The random draws (starting point, then one neighbor per step from
         * the first stream of a fresh provider) match the historical sequential
         * implementation, so a fixed stream setup yields the same walk path.
         *
         * @param problemDefinition The problem being solved.
         * @param evaluator The evaluator responsible for assessing solutions.
         * @param targetAcceptanceProbability The desired initial probability of accepting a worse solution (e.g., 0.8).
         * @param sampleSize The number of random walk steps to take.
         * @param replicationsPerEvaluation Strategy for replications (typically 1 is fine for a rough temperature estimate).
         * @return A dynamically calculated initial temperature.
         */
        @JvmStatic
        fun estimateInitialTemperature(
            problemDefinition: ProblemDefinition,
            evaluator: EvaluatorIfc,
            targetAcceptanceProbability: Double = 0.8,
            sampleSize: Int = 100,
            replicationsPerEvaluation: ReplicationPerEvaluationIfc = FixedReplicationsPerEvaluation(1)
        ): Double {
            require(targetAcceptanceProbability > 0.0 && targetAcceptanceProbability < 1.0) {
                "Target probability must be strictly between 0 and 1"
            }
            require(sampleSize > 0) { "The sample size must be positive" }

            // The solver instance supplies the walk's stream (the first stream of a fresh
            // provider, matching the historical behavior) and the argument for the
            // replications strategy. It is never run.
            val randomWalk = RandomWalkSolver(
                problemDefinition = problemDefinition,
                evaluator = evaluator,
                maximumIterations = sampleSize,
                replicationsPerEvaluation = replicationsPerEvaluation,
                name = "TempEstimationRandomWalk"
            )
            val rnStream = randomWalk.rnStream
            val numReps = replicationsPerEvaluation.numReplicationsPerEvaluation(randomWalk)

            // Generate the full walk path (starting point + sampleSize neighbor steps) with
            // the default input-randomization neighbor function used by RandomWalkSolver.
            val start = problemDefinition.startingPoint(rnStream)
            val chain = InitialTemperatureEstimator.generateWalkPath(
                start = start,
                steps = sampleSize,
                rnStream = rnStream
            ) { point, stream -> point.randomizeInputVariable(stream) }

            // Evaluate every point of the chain (including the start) as one batched
            // request; the linked set dedupes revisits while preserving tape order.
            val pointsToEvaluate: Set<InputMap> = LinkedHashSet(chain)
            val modelInputs = pointsToEvaluate.map { inputMap ->
                ModelInputs(
                    modelIdentifier = problemDefinition.modelIdentifier,
                    numReplications = numReps,
                    inputs = inputMap,
                    responseNames = problemDefinition.allResponseNames.toSet()
                )
            }
            val request = EvaluationRequest(problemDefinition.modelIdentifier, modelInputs)
            val solutions = evaluator.evaluate(request)
            val byInput = InitialTemperatureEstimator.solutionsByInput(solutions)

            // Fallback covers the (unlikely) all-improving walk and unusable evaluations.
            return InitialTemperatureEstimator.estimateFromChain(
                chain, byInput, targetAcceptanceProbability,
                // this path evaluates the whole chain in one request, so the clock is already
                // common; naming it keeps that a property of the code rather than a coincidence
                SolutionScorer(evaluator.evaluationClock)
            ) ?: defaultInitialTemperature
        }
    }


}
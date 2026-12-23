package ksl.simopt.solvers.algorithms

import ksl.simopt.solvers.SolverAlgorithm
import ksl.simopt.evaluator.EvaluatorIfc
import ksl.simopt.evaluator.InputsAndConfidenceIntervalEquality
import ksl.simopt.evaluator.Solution
import ksl.simopt.evaluator.SolutionChecker
import ksl.simopt.evaluator.SolutionEqualityIfc
import ksl.simopt.problem.ProblemDefinition
import ksl.simopt.solvers.FixedReplicationsPerEvaluation
import ksl.simopt.solvers.ReplicationPerEvaluationIfc
import ksl.utilities.distributions.Normal
import ksl.utilities.random.rng.RNStreamProvider
import ksl.utilities.random.rng.RNStreamProviderIfc
import ksl.utilities.statistics
import kotlin.math.abs
import kotlin.math.ceil

/**
 *  If supplied, this function will be used to determine the size of the elite sample
 *  during the cross-entropy process. Supplying a function can permit dynamic changes
 *  when determining the elite sample.
 */
fun interface EliteSizeIfc {

    fun eliteSize(ceSolver: CrossEntropySolver): Int

}

/**
 *  If supplied, this function will be used to determine the size of the cross-entropy
 *  sample during the cross-entropy process. Supplying a function can permit dynamic
 *  changes when determining the size of the cross-entropy sample (population).
 */
fun interface SampleSizeFnIfc {
    fun sampleSize(ceSolver: CrossEntropySolver): Int
}

/**
 * Constructs an instance of CrossEntropySolver with specified parameters.
 *
 * @param evaluator The evaluator responsible for assessing the quality of solutions. Must implement the EvaluatorIfc interface.
 * @param streamNum the single random number stream number for the solver; defaults to 0 (the next available stream).
 * The solver's base stream uses this number, and the attached sampler is given the next available stream from the same
 * provider, so the base and the sampler are distinct.
 * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider, so each solver has
 * its own streams.
 * @param ceSampler the cross-entropy sampler (reference distribution). By default this is a [CENormalSampler]. The
 * supplied sampler is attached to this solver (adopted onto the solver's provider), so a sampler can be built and
 * exercised standalone and then handed to the solver. The sampler cannot be changed while the solver is running.
 * @param maximumIterations The maximum number of iterations allowed for the search process.
 * @param replicationsPerEvaluation Strategy to determine the number of replications to perform for each evaluation.
 * @param solutionEqualityChecker Used when testing if solutions have converged for equality between solutions.
 * The default is [InputsAndConfidenceIntervalEquality], which checks if the inputs are the same and their
 * is no statistical difference between the solutions
 * @param name Optional name identifier for this instance of solver.
 */
class CrossEntropySolver @JvmOverloads constructor(
    problemDefinition: ProblemDefinition,
    evaluator: EvaluatorIfc,
    streamNum: Int = 0,
    streamProvider: RNStreamProviderIfc = RNStreamProvider(),
    ceSampler: CESampler = CENormalSampler(problemDefinition),
    maximumIterations: Int = ceDefaultMaxIterations,
    replicationsPerEvaluation: ReplicationPerEvaluationIfc,
    solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality(),
    name: String? = null
) : StochasticSolver(problemDefinition,
    evaluator, maximumIterations,
    replicationsPerEvaluation, streamNum,
    streamProvider, name
) {

    /** [SolverAlgorithm.CROSS_ENTROPY] */
    override val algorithm: SolverAlgorithm?
        get() = SolverAlgorithm.CROSS_ENTROPY

    /**
     * Constructs an instance of CrossEntropySolver with specified parameters.
     *
     * @param evaluator The evaluator responsible for assessing the quality of solutions. Must implement the EvaluatorIfc interface.
     * @param streamNum the single random number stream number for the solver; defaults to 0 (the next available stream).
     * @param streamProvider the provider of random number streams; defaults to a fresh RNStreamProvider, so each solver
     * has its own streams.
     * @param ceSampler the cross-entropy sampler (reference distribution). By default this is a [CENormalSampler]; it is
     * attached to this solver (adopted onto the solver's provider).
     * @param maximumIterations The maximum number of iterations allowed for the search process.
     * @param replicationsPerEvaluation The number of replications to perform for each evaluation of a solution.
     * @param name Optional name identifier for this instance of the solver.
     */
    @JvmOverloads
    @Suppress("unused")
    constructor(
        problemDefinition: ProblemDefinition,
        evaluator: EvaluatorIfc,
        streamNum: Int = 0,
        streamProvider: RNStreamProviderIfc = RNStreamProvider(),
        ceSampler: CESampler = CENormalSampler(problemDefinition),
        maximumIterations: Int = ceDefaultMaxIterations,
        replicationsPerEvaluation: Int = defaultReplicationsPerEvaluation,
        solutionEqualityChecker: SolutionEqualityIfc = InputsAndConfidenceIntervalEquality(),
        name: String? = null
    ) : this(problemDefinition,
        evaluator, streamNum, streamProvider, ceSampler, maximumIterations,
        FixedReplicationsPerEvaluation(replicationsPerEvaluation),
        solutionEqualityChecker, name
    )

    /**
     *  The cross-entropy sampler (reference distribution). The Cross-Entropy method permits different
     *  reference distributions; assigning a new sampler attaches it to this solver — adopting it onto
     *  the solver's stream provider on a stream distinct from the solver's base stream. A sampler
     *  cannot be changed while the solver is running.
     */
    var ceSampler: CESampler = ceSampler
        set(value) {
            attachSampler(value)
            field = value
        }

    init {
        // The property initializer above set the backing field directly (Kotlin bypasses the custom
        // setter for initializers), so attach the initial sampler here — after StochasticSolver has
        // allocated the base stream — onto this solver's provider.
        attachSampler(ceSampler)
    }

    /**
     *  Attaches [sampler] to this solver: validates its dimension against the problem and adopts it onto
     *  the solver's stream provider (on a distinct stream). Changing the sampler is rejected while a run
     *  is in progress, using the solver's iterative-process lifecycle.
     */
    private fun attachSampler(sampler: CESampler) {
        require(!iterativeProcess.isRunning) {
            "The cross-entropy sampler cannot be changed while the solver is running."
        }
        require(sampler.dimension == problemDefinition.inputSize) {
            "The sampler dimension (${sampler.dimension}) must equal the problem input size (${problemDefinition.inputSize})."
        }
        sampler.attachStreamProvider(streamProvider)
    }

    /**
     *  If supplied, this function will be used to determine the size of the elite sample
     *  during the cross-entropy process. Supplying a function can permit dynamic changes
     *  when determining the elite sample.
     */
    var eliteSizeFn: EliteSizeIfc? = null

    /**
     *  If supplied, this function will be used to determine the size of the cross-entropy
     *  sample during the cross-entropy process. Supplying a function can permit dynamic
     *  changes when determining the size of the cross-entropy sample (population).
     */
    var sampleSizeFn: SampleSizeFnIfc? = null

    /**
     * A value between 0 and 1 that represents the proportion of the CE sample
     * that determines the elite sample. By default, this is 0.1, which can be controlled globally via the companion
     * object's [defaultElitePct].
     */
    var elitePct: Double = defaultElitePct
        set(value) {
            require(value > 0) { "The elite percentage must be greater than 0" }
            require(value < 1) { "The elite percentage must be less than 1" }
            field = value
        }

    /** The sample size associated with the CE algorithm used to determine the elite solutions.
     * By default, this is determined by the function recommendCESampleSize() within
     * the companion object.
     * The value cannot be less than [defaultMinCESampleSize] or greater than [defaultMaxCESampleSize]
     */
    var ceSampleSize: Int = minOf(recommendCESampleSize(), defaultMaxCESampleSize)
        set(value) {
            require(value >= defaultMinCESampleSize) { "The CE sample size must be >= $defaultMinCESampleSize" }
            field = minOf(value, defaultMaxCESampleSize)
        }

    /**
     *  Holds the solutions that are considered the most recent
     *  set of elite solutions ordered from the best.
     */
    private var myEliteSolutions = mutableListOf<Solution>()

    /**
     *  The current list of elite solutions ordered from the best
     */
    @Suppress("unused")
    val elites: List<Solution> get() = myEliteSolutions

    /**
     *  Used to check if the last set of solutions that were captured
     *  are the same.
     */
    val solutionChecker: SolutionChecker = SolutionChecker(solutionEqualityChecker,
        defaultNoImproveThresholdForCE)

    /** If [eliteSizeFn] is supplied it will be used; otherwise, the elite percentage is used
     * to determine the size of the elite sample.
     *
     *  @return determines the size of the elite sample
     */
    fun eliteSize(): Int {
        return eliteSizeFn?.eliteSize(this) ?: maxOf(ceil(elitePct * ceSampleSize).toInt(),
            defaultMinEliteSize)
    }

    /** If [sampleSizeFn] is supplied it will be used; otherwise, the value of [ceSampleSize] is used
     * to determine the size of the cross-entropy sample (population).
     *
     *  @return determines the size of the cross-entropy sample (population).
     */
    fun sampleSize(): Int {
        return sampleSizeFn?.sampleSize(this) ?: ceSampleSize
    }

    override fun initializeIterations() {
        val initialPoint = startingPoint ?: startingPoint()
        ceSampler.initializeParameters(initialPoint.inputValues)
        myEliteSolutions.clear()
        solutionChecker.clear()
        logger.debug { "Solver: $name : initialized with CE Sampler's parameters" }
        logger.debug { "Initial parameters = $initialPoint" }
    }

    override fun mainIteration() {
        // Generate the cross-entropy sample population
        val points = ceSampler.sample(sampleSize())
        // Convert the points to be able to evaluate.
        val inputs = problemDefinition.convertPointsToInputs(points)
        // request evaluations for solutions
        val evaluations = requestEvaluations(inputs)
        val results = evaluations.values.toList()
        if (results.isEmpty()) {
            // Returning will cause no updating on this iteration.
            // New points will be generated for another try on the next iteration.
            return
        }
        // At least one result, so proceed with processing.
        // Process the results to find the elites. This should fill myElites.
        myEliteSolutions = findEliteSolutions(results)
        // convert elite solutions to points
        val elitePoints = extractSolutionInputPoints(myEliteSolutions)
        // update the sampler's parameters
        ceSampler.updateParameters(elitePoints)
        // specify the current solution
        currentSolution = myEliteSolutions.first()
        // capture the last solution
        solutionChecker.captureSolution(currentSolution)
    }

    override fun isStoppingCriteriaSatisfied(): Boolean {
        return solutionQualityEvaluator?.isStoppingCriteriaReached(this) ?: checkForConvergence()
    }

    private fun checkForConvergence(): Boolean {
        // need to check for convergence of sampler
        // need to check for no solution improvement
        return solutionChecker.checkSolutions()|| ceSampler.hasConverged()
    }

    private fun findEliteSolutions(results: List<Solution>): MutableList<Solution> {
        return results.sorted().take(eliteSize()).toMutableList()
    }

    /**
     *  The mean coefficient of variation of the sampling distribution: the average, over the
     *  problem's dimensions, of the standard deviation divided by the absolute mean. This is the
     *  quantity the sampler's own convergence test compares against its threshold, so it is the
     *  direct measurement of the reference distribution collapsing onto a point.
     *
     *  Returns NaN when the sampler does not expose mean and standard deviation parameters
     *  (only `CENormalSampler` does today), and skips any dimension whose mean is zero, where
     *  the ratio is undefined. A dimension count of zero after skipping also yields NaN.
     */
    private fun samplerMeanCoefficientOfVariation(): Double {
        val sampler = ceSampler as? CENormalSampler ?: return Double.NaN
        val means = sampler.means
        val stdDevs = sampler.stdDeviations
        var total = 0.0
        var counted = 0
        for (i in means.indices) {
            val m = abs(means[i])
            if (m > 0.0) {
                total += stdDevs[i] / m
                counted++
            }
        }
        return if (counted == 0) Double.NaN else total / counted
    }

    override fun extractSolverSpecificState(): Map<String, Double> {
        if (myEliteSolutions.isEmpty()) {
            return linkedMapOf(
                "eliteCount" to 0.0,
                "eliteSpread" to Double.NaN,
                "samplerMeanCV" to samplerMeanCoefficientOfVariation()
            )
        }
        val fitness = myEliteSolutions.map { it.recordedPenalizedObjFncValue }.toDoubleArray()
        // A single elite has no spread; Statistic reports NaN for a sample of one, which is the
        // honest answer and matches how the population solvers report an unmeasurable quantity.
        return linkedMapOf(
            "eliteCount" to fitness.size.toDouble(),
            "eliteSpread" to fitness.statistics().standardDeviation,
            "samplerMeanCV" to samplerMeanCoefficientOfVariation()
        )
    }

    override fun toString(): String {
        return """
        CrossEntropySolver(
            elitePct = $elitePct,
            ceSampleSize = $ceSampleSize,
            eliteSize = ${eliteSize()},
            eliteSizeFn = ${if (eliteSizeFn != null) "Provided" else "None"},
            sampleSizeFn = ${if (sampleSizeFn != null) "Provided" else "None"},
            noImproveThreshold = ${solutionChecker.noImproveThreshold},
            ceSampler = ${ceSampler::class.simpleName},
            base = ${super.toString().prependIndent("    ").trimStart()}
        )
    """.trimIndent()
    }

    override val configurationProperties: Map<String, String>
        get() = super.configurationProperties + linkedMapOf(
            "elitePct" to elitePct.toString(),
            "ceSampleSize" to ceSampleSize.toString(),
            "eliteSize" to eliteSize().toString(),
            "eliteSizeFn" to if (eliteSizeFn != null) "Provided" else "None",
            "sampleSizeFn" to if (sampleSizeFn != null) "Provided" else "None",
            "noImproveThreshold" to solutionChecker.noImproveThreshold.toString(),
            "ceSampler" to (ceSampler::class.simpleName ?: "")
        )

    companion object {

        /**
         *  Extracts the supplied solutions to a list that contains the input points
         *  associated with each solution.
         *  @param solutions the list of solutions to convert
         *  @return the extracted input points
         */
        fun extractSolutionInputPoints(solutions: List<Solution>): List<DoubleArray> {
            val points = mutableListOf<DoubleArray>()
            for (solution in solutions) {
                points.add(solution.inputMap.inputValues)
            }
            return points
        }

        /**
         *  Based on the theory in See [Chen and Kelton (1999)](https://dl.acm.org/doi/pdf/10.1145/324138.324272),
         *  this function computes a recommended cross-entropy sample size. The sample size may be sufficient
         *  to adequately estimate the quantile associated with the desired elite percentage using
         *  on a desired quantile confidence level and an adjusted half-width bound for the associated
         *  quantile proportion.
         *  @param elitePct a value between 0 and 1 that represents the proportion of the CE sample
         *  that determines the elite sample. By default, this is [defaultElitePct].
         *  @param ceQuantileConfidenceLevel A value between 0 and 1 that represents the approximate confidence
         *  level for estimating the quantile from the cross-entropy sample. By default, this is [defaultCEQuantileConfidenceLevel].
         *  @param maxProportionHalfWidth A value between 0 and max(0,[defaultElitePct]) that represents the
         *  confidence level half-width bound on the proportion estimate for determining the
         *  quantile from the cross-entropy sample. By default, this is [defaultMaxProportionHalfWidth].
         */
        fun recommendCESampleSize(
            elitePct: Double = defaultElitePct,
            ceQuantileConfidenceLevel: Double = defaultCEQuantileConfidenceLevel,
            maxProportionHalfWidth: Double = defaultMaxProportionHalfWidth,
        ): Int {
            require((0 < elitePct) && (elitePct < 1)) { "The elite percentage must be in (0,1)" }
            require((0 < ceQuantileConfidenceLevel) && (ceQuantileConfidenceLevel < 1)) { "The CE quantile confidence level must be in (0,1)" }
            require(maxProportionHalfWidth > 0) { "The default cross-entropy proportion half-width bound must be greater than 0" }
            val max = maxOf(elitePct, 1 - elitePct)
            require(maxProportionHalfWidth < max) { "The default cross-entropy proportion half-width bound must be less than $max" }
            val a = 1.0 - ceQuantileConfidenceLevel
            val a2 = a / 2.0
            val z = Normal.stdNormalInvCDF(1.0 - a2)
            val n = z * z * elitePct * (1.0 - elitePct) / (maxProportionHalfWidth * maxProportionHalfWidth)
            return ceil(n).toInt()
        }

        /**
         * A value between 0 and 1 that represents the default proportion of the CE sample
         * that determines the elite sample. By default, this is 0.1.
         */
        @JvmStatic
        var defaultElitePct: Double = 0.1
            set(value) {
                require(value > 0) { "The default elite percentage must be greater than 0" }
                require(value < 1) { "The default elite percentage must be less than 1" }
                field = value
            }

        /**
         * A value between 0 and 1 that represents the default approximate confidence
         * level for estimating the quantile from the cross-entropy sample. By default, this is 0.95.
         */
        @JvmStatic
        var defaultCEQuantileConfidenceLevel: Double = 0.95
            set(value) {
                require(value > 0) { "The default cross-entropy quantile confidence level must be greater than 0" }
                require(value < 1) { "The default cross-entropy quantile confidence level must be less than 1" }
                field = value
            }

        /**
         * A value between 0 and max(0,[defaultElitePct]) that represents the default confidence level half-width
         * bound on the proportion estimate for determining the quantile from the cross-entropy
         * sample. By default, this is 0.1. See [Chen and Kelton (1999)](https://dl.acm.org/doi/pdf/10.1145/324138.324272)
         */
        @JvmStatic
        var defaultMaxProportionHalfWidth: Double = 0.1
            set(value) {
                require(value > 0) { "The default cross-entropy proportion half-width bound must be greater than 0" }
                val max = maxOf(defaultElitePct, 1 - defaultElitePct)
                require(value < max) { "The default cross-entropy proportion half-width bound must be less than $max" }
                field = value
            }

        /**
         * This value is used as the default minimum size of the elite sample. By default, set to 5.
         * The size of elite sample must be at least 1 or more.
         */
        @JvmStatic
        var defaultMinEliteSize: Int = 5
            set(value) {
                require(value > 0) { "The default minimum elite size must be >= 1" }
                field = value
            }

        /**
         * This value is used as the default minimum size for the cross-entropy population sample.
         * By default, set to 10. The size of elite sample must be 2 or more.
         */
        @JvmStatic
        var defaultMinCESampleSize: Int = 10
            set(value) {
                require(value > 1) { "The default minimum elite size must be greater than 1" }
                field = value
            }

        /**
         * This value is used as the default termination threshold for the largest number of iterations, during which no
         * improvement of the best function value is found. By default, set to 5.
         */
        @JvmStatic
        var defaultNoImproveThresholdForCE: Int = 5
            set(value) {
                require(value > 0) { "The default no improvement threshold must be greater than 0" }
                field = value
            }

        /**
         *  This value is used to help determine the cross-entropy sample size (population) that is
         *  processed to determine the elite sample. By default, this value is 100.
         *  This value represents the default maximum CE population size that is permissible.
         */
        @JvmStatic
        var defaultMaxCESampleSize: Int = 100
            set(value) {
                require(value >= 1) { "The default CE maximum sample size must be >= 1" }
                field = value
            }

        /**
         *  The maximum number of iterations permitted for the main loop for the Cross-Entropy method. This must be
         *   greater than 0.
         */
        @JvmStatic
        var ceDefaultMaxIterations: Int = 100
            set(value) {
                require(value >= 1) { "The default CE maximum number of iterations must be >= 1" }
                field = value
            }
    }

}
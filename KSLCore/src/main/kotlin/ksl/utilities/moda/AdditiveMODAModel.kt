package ksl.utilities.moda

import ksl.utilities.io.KSL
import ksl.utilities.io.dbutil.Database
import ksl.utilities.io.dbutil.DatabaseIfc
import java.nio.file.Path

/**
 *  Represents a multi-objective decision analysis (MODA) model that uses
 *  an additive model for the attribute valuation.  The supplied weights
 *  must correspond to weights within the model.
 *
 *  @param metricDefinitions the definition for each metric and the value function
 *  to apply for the metric
 *  @param weights the weights for each metric, by default they will be equal
 *
 */
class AdditiveMODAModel(
    metricDefinitions: Map<MetricIfc, ValueFunctionIfc>,
    weights: Map<MetricIfc, Double> = makeEqualWeights(metricDefinitions.keys),
    name: String? = null
) : MODAModel(metricDefinitions, name) {

    private val myWeights = mutableMapOf<MetricIfc, Double>() //TODO consider Map<String, Double> with key = metric.name

    init {
        assignWeights(weights)
    }

    /**
     *  Constructs a default additive MODA model. The supplied [names] are
     *  used to create default metrics using linear value functions with equal weighting.
     */
    constructor(names: Set<String>) : this(
        assignLinearValueFunctions(createDefaultMetrics(names))
    )

    /**
     *  Changes or assigns the weights for the additive model. The required number
     *  of metrics must be the number of metrics defined for the model. And,
     *  the metrics must all be in the model. Every weight must be finite and not negative, and the
     *  weights must have a positive total; [weightsProblem] says whether a set of weights is acceptable.
     *  The weights are normalized to sum to 1.0, so each lies from 0 to 1, even when their total would
     *  overflow.
     */
    fun assignWeights(weights: Map<MetricIfc, Double>) {
        require(weights.keys.size == metricFunctionMap.keys.size) { "The supplied number of metrics does not match the required number of metrics!" }
        for (metric in weights.keys) {
            require(metrics.contains(metric)) { "The supplied weight's metric is not in the model" }
        }
        val problem = weightsProblem(weights.values)
        require(problem == null) { problem!! }
        val normalized = normalized(weights.values.toList())
        // copied before the clear: the argument may be this model's own weights
        val weighted = weights.keys.toList()
        myWeights.clear()
        for ((i, metric) in weighted.withIndex()) {
            myWeights[metric] = normalized[i]
        }
    }

    val weights: Map<MetricIfc, Double>
        get() = myWeights

    /**
     *  Replaces the metrics and their weights together: the metrics as [MODAModel.defineMetrics] defines them,
     *  then [weights] as [assignWeights] assigns them. [weights] must have a weight for exactly the metrics of
     *  [definitions], acceptable to [weightsProblem]; both are checked before anything changes, so a refusal leaves
     *  the model as it was.
     */
    fun defineMetrics(definitions: Map<MetricIfc, ValueFunctionIfc>, weights: Map<MetricIfc, Double>) {
        require(weights.keys == definitions.keys) {
            "The weights must be for exactly the metrics being defined: ${definitions.keys.map { it.name }}, " +
                    "but were for ${weights.keys.map { it.name }}"
        }
        val problem = weightsProblem(weights.values)
        require(problem == null) { problem!! }
        // copied first: redefining the metrics resets this model's own weights, which the argument may be
        val given = weights.toMap()
        defineMetrics(definitions)
        assignWeights(given)
    }

    /** Gives newly defined metrics equal weights, and an empty set of metrics no weights. */
    override fun metricsRedefined() {
        myWeights.clear()
        if (metrics.isNotEmpty()) assignWeights(makeEqualWeights(metrics))
    }

    override fun multiObjectiveValue(alternative: String): Double {
        require(myAlternatives.contains(alternative)) { "The supplied alternative = $alternative is not part of the model." }
        val values = valuesByAlternative(alternative)
        var sum = 0.0
        for ((metric, value) in values) {
            val w = weights[metric]!!
            sum = sum + w * value
        }
        return sum
    }

    override fun toString(): String {
        val sb = StringBuilder().apply {
            appendLine("MODA Results")
            appendLine("-------------------------------------------")
            appendLine("Metrics")
            for ((metric, weight) in weights) {
                append("\t ${metric.name}")
                // The domain the model evaluated against, which is what explains the values below.
                append("\t domain = ${effectiveDomainOf(metric)}")
                append("\t direction = ${metric.direction}")
                append("\t weight = $weight")
                if (metric.unitsOfMeasure != null) {
                    append("\t units = ${metric.unitsOfMeasure}")
                }
                appendLine()
            }
            appendLine()
            appendLine("-------------------------------------------")
            appendLine("Alternative Scores:")
            appendLine(alternativeScoresAsDataFrame())
            appendLine("Alternative Values:")
            appendLine(alternativeValuesAsDataFrame())
            appendLine("Alternative Ranks:")
            appendLine(alternativeRanksAsDataFrame())
        }
        return sb.toString()
    }

    /**
     *  Extracts metric data for use in databases and other applications.
     */
    fun metricData(): List<MetricData> {
        val list = mutableListOf<MetricData>()
        for ((m, w) in weights) {
            // Record the domain the values were actually computed over, not the declared one.
            val md = m.metricData(this.name, w, effectiveDomainOf(m))
            list.add(md)
        }
        return list
    }

    /**
     *  Returns the results as a database holding ScoreData, ValueData, and OverallValueData
     *  tables (tblScores, tblValues, tblOverall).
     *  @param dbName the name of the database on the disk
     *  @param dir the directory to hold the database on the disk
     */
    fun resultsAsDatabase(
        dbName: String,
        dir: Path = KSL.dbDir,
        deleteIfExists: Boolean = true
    ): DatabaseIfc = ModaSnapshot.of(this).resultsAsDatabase(
        dbName, dir, deleteIfExists, modaName = this.label ?: this.name
    )

    /**
     *  Returns the results as an H2 database in memory, holding the same tables as [resultsAsDatabase].
     *  The database lives until its `close()`; its `saveToFile` keeps it in an H2 file.
     *  @param dbName the label of the database
     */
    fun resultsAsInMemoryDatabase(dbName: String): Database =
        ModaSnapshot.of(this).resultsAsInMemoryDatabase(dbName, modaName = this.label ?: this.name)

    companion object {

        /**
         *  Sums the weights. Can be used to process weights
         */
        fun sumWeights(weights: Map<MetricIfc, Double>): Double {
            var sum = 0.0
            for ((_, weight) in weights) {
                sum = sum + weight
            }
            return sum
        }

        /**
         *  The reason [weight] cannot be a weight, or null when it can: a weight must be a finite number that is
         *  not negative. Zero is allowed.
         */
        fun weightProblem(weight: Double): String? = when {
            weight.isNaN() -> "A weight must be a number, but was NaN"
            weight.isInfinite() -> "A weight must be finite, but was $weight"
            weight < 0.0 -> "A weight must not be negative, but was $weight"
            else -> null
        }

        /**
         *  The reason [weights] cannot be a set of weights, or null when they can: the first weight that
         *  [weightProblem] refuses, or a total that is not positive (every weight zero, or no weights).
         */
        fun weightsProblem(weights: Collection<Double>): String? {
            for (weight in weights) {
                weightProblem(weight)?.let { return it }
            }
            if (weights.none { it > 0.0 }) return "The weights must have a positive total, but every weight was zero"
            return null
        }

        /** Whether [weights] are acceptable as a set of weights: true when [weightsProblem] gives null. */
        fun areValidWeights(weights: Collection<Double>): Boolean = weightsProblem(weights) == null

        /**
         *  [weights], acceptable to [weightsProblem], divided by their total. They are first divided by the
         *  largest, so a total that would overflow does not.
         */
        internal fun normalized(weights: List<Double>): List<Double> {
            val largest = weights.max()
            val scaled = weights.map { it / largest }
            val total = scaled.sum()
            return scaled.map { it / total }
        }

        /**
         *  Mutates the supplied array such that the elements sum to 1.0. Every weight must be finite and not
         *  negative, with a positive total, as [weightsProblem] judges.
         */
        fun normalizeWeights(weights: DoubleArray) {
            require(weights.isNotEmpty()) { "The weights array was empty" }
            val problem = weightsProblem(weights.toList())
            require(problem == null) { problem!! }
            // each weight is its own quotient, so a zero weight stays zero and none goes below it
            for ((i, w) in normalized(weights.toList()).withIndex()) {
                weights[i] = w
            }
        }
    }

}
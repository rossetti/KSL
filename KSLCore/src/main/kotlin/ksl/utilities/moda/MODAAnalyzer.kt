package ksl.utilities.moda

import ksl.utilities.Interval
import ksl.utilities.io.KSL
import ksl.utilities.io.dbutil.Database
import ksl.utilities.io.dbutil.DatabaseIfc
import ksl.utilities.io.dbutil.DbTableData
import ksl.utilities.io.dbutil.WithinRepViewData
import ksl.utilities.io.toDataFrame
import ksl.utilities.collections.ObservationDataDb
import ksl.utilities.statistic.*
import java.io.PrintWriter
import java.nio.file.Path

/**
 * @param responseName the name of the response or counter to be included in the analysis
 * @param direction the indication of the direction of value that provides the context for evaluation based on the
 * response value, with two cases: 1) bigger values are considered better or 2) smaller values are considered
 * better. The default is SmallerIsBetter.
 * @param weight the swing weight associated with the response. The default is 1.0. It must be finite and not
 * negative (see [AdditiveMODAModel.weightProblem]); zero is allowed, and the weights of a study must have a positive
 * total when its models are built. The weights are normalized to ultimately be between 0 and 1. A common equal weight
 * will lead to equal weighting of the responses. To change a weight, use [MODAAnalyzer.changeWeights].
 * @param valueFunction the value function associated with the response. The default is a linear value function.
 * @param domain an interval that specifies the set of possible values for the response. The default is 0.0 to Double.Max_Value.
 * If the lower limit or upper limit of the domain is negative infinity, positive infinity, -Double.MAX_VALUE, or Double.MAX_VALUE then
 * that limit is open, and the analyzer fills it from the data it scores (see [MODAAnalyzer.recommendDomainInterval]). A
 * limit that is not open is kept, and the analyzer refuses a response with a value beyond it
 * (see [MODAAnalyzer.domainProblems]).
 * @param unitsOfMeasure an optional description of the units of measure for the response
 * @param description an optional narrative explanation of the response
 */
data class MODAAnalyzerData(
    val responseName: String,
    val direction: MetricIfc.Direction = MetricIfc.Direction.SmallerIsBetter,
    @set:Deprecated(
        "Change a weight with MODAAnalyzer.changeWeights. The setter remains so that compiled code using it still " +
                "runs; an analyzer checks the weights it reads when it is built."
    )
    var weight: Double = 1.0,
    val valueFunction: ValueFunctionIfc = LinearValueFunction(),
    val domain: Interval = Interval(0.0, Double.MAX_VALUE),
    var unitsOfMeasure: String? = null,
    var description: String? = null
) {
    init {
        require(responseName.isNotBlank()) { "The response name must not be empty or blank" }
        val problem = AdditiveMODAModel.weightProblem(weight)
        require(problem == null) { "The weight of response $responseName is refused: $problem" }
    }
}

/**
 * @param alternativeNames the set of names representing the experiments or scenarios
 * to be evaluated.
 * @param responseDefinitions A specification of the name of the response, its
 * associated weight, metric, and value function within a Set
 * @param responseData the data to use for the analysis
 */
class MODAAnalyzer(
    private val alternativeNames: Set<String>,
    private val responseDefinitions: Set<MODAAnalyzerData>,
    responseData: List<WithinRepViewData>
) {

    /** The names of the responses as supplied within the response definitions
     */
    val responseNames: Set<String>

    /**
     *  Represents the remaining response data that is used in the analysis
     *  after filtering by alternative name and response names
     */
    private val myResponseData: List<WithinRepViewData>

    private var myMODAByRepMap = mutableMapOf<Int, AdditiveMODAModel>()

    /**
     *  The number of replications each alternative is scored on: the fewest replications among the study's
     *  experiments. An experiment run for more is scored on its first replications (smallest replication
     *  numbers first), so every alternative has the same number and replications with the same number stay
     *  paired.
     */
    val replicationsScored: Int

    val modaByReplication: Map<Int, AdditiveMODAModel>
        get() = myMODAByRepMap

    private var myMCBObjValMap = mutableMapOf<String, MutableList<Double>>()
    val overallValueByAlternative: Map<String, List<Double>>
        get() = myMCBObjValMap

    private val responseMetrics: Map<String, MetricIfc>
    private val metricDefinitions: Map<MetricIfc, ValueFunctionIfc>
    private val weights: MutableMap<MetricIfc, Double>

    init {
        require(alternativeNames.isNotEmpty()) { "The number of alternatives/scenarios/experiment names must be >=1" }
        require(responseDefinitions.isNotEmpty()) { "The number of response names must be >= 1" }
        require(responseData.isNotEmpty()) { "The supplied response data must not be empty" }
        val responseSet = mutableSetOf<String>()
        // gather the response names
        for (responseDefinition in responseDefinitions) {
            responseSet.add(responseDefinition.responseName)
        }
        responseNames = responseSet
        // the weights as read now, each by the rule and their total positive
        for (definition in responseDefinitions) {
            val problem = AdditiveMODAModel.weightProblem(definition.weight)
            require(problem == null) { "The weight of response ${definition.responseName} is refused: $problem" }
        }
        val weightsProblem = AdditiveMODAModel.weightsProblem(responseDefinitions.map { it.weight })
        require(weightsProblem == null) { "The response weights are refused: $weightsProblem" }
        // filter the data to required alternatives, number of replications, and response names
        val rd = filterWithinRepViewData(alternativeNames, responseNames, responseData)
        require(rd.isNotEmpty()) { "The filtered response data had no remaining records. Check KSL.log for more details." }
        myResponseData = rd
        replicationsScored = rd.filter { it.exp_name == rd.first().exp_name }.map { it.rep_id }.distinct().size
        // every domain must be completed from, and hold, the data the analyzer will score
        val problems = domainProblemsOf(responseDefinitions, rd)
        require(problems.isEmpty()) {
            "The domains of these responses cannot hold their data: " +
                problems.entries.joinToString("; ") { (name, reason) -> "$name: $reason" }
        }
        // set up the definition maps here
        val rMap = mutableMapOf<String, MetricIfc>()
        val mMap = mutableMapOf<MetricIfc, ValueFunctionIfc>()
        val wMap = mutableMapOf<MetricIfc, Double>()
        for (responseDefinition in responseDefinitions) {
            val m = createMetric(responseDefinition, rd)
            rMap[responseDefinition.responseName] = m
            mMap[m] = responseDefinition.valueFunction
            wMap[m] = responseDefinition.weight
        }
        responseMetrics = rMap
        metricDefinitions = mMap
        weights = wMap
    }

    /**
     *  Creates the metrics needed for the MODA analysis. Ensures reasonable metric domains
     *  that cannot be changed (rescaled) based on MODA processing. The domain is the declared one with its open
     *  limits filled from the data the analyzer scores; construction has already checked that it holds that data.
     */
    private fun createMetric(
        responseDefinition: MODAAnalyzerData,
        scoredData: List<WithinRepViewData>
    ): Metric {
        val responseName = responseDefinition.responseName
        val data = valuesOf(responseName, scoredData)
        val domain = completeDomain(responseDefinition.domain, data)!!
        val metric = Metric(responseName, domain, allowLowerLimitAdjustment = false, allowUpperLimitAdjustment = false)
        metric.direction = responseDefinition.direction
        metric.description = responseDefinition.description
        metric.unitsOfMeasure = responseDefinition.unitsOfMeasure
        return metric
    }

    /**
     *  Changes or assigns the weights for the additive model. The keys to
     *  the map are the names of the responses. The values to the map are the weights.
     *  Each weight must be finite and not negative, and the weights must have a positive total
     *  (see [AdditiveMODAModel.weightProblem] and [AdditiveMODAModel.weightsProblem]). Everything is checked
     *  before any weight changes, so a refusal leaves the weights as they were.
     */
    fun changeWeights(newWeights: Map<String, Double>) {
        require(newWeights.keys.size == weights.size) { "The supplied number of weights does not match the required number of weights!" }
        // every name and weight, and the total, are checked before any weight changes
        for ((rn, w) in newWeights) {
            require(responseNames.contains(rn)) { "The supplied response $rn is not a valid response name" }
            val problem = AdditiveMODAModel.weightProblem(w)
            require(problem == null) { "The weight of response $rn is refused: $problem" }
        }
        val totalProblem = AdditiveMODAModel.weightsProblem(newWeights.values)
        require(totalProblem == null) { "The weights are refused: $totalProblem" }
        for ((rn, w) in newWeights) {
            weights[responseMetrics[rn]!!] = w
        }
    }

    /**
     *  Causes the analyzer to analyze the data to produce MODA models for
     *  each replication and results for an overall multiple comparison
     *  of the value scoring of each alternative.
     */
    fun analyze() {
        myMODAByRepMap.clear()
        myMCBObjValMap.clear()
        val scoresByRep = processWithinRepViewData()
        if (scoresByRep.isEmpty()) {
            KSL.logger.info { "MODAAnalyzer: after processing within replication view data there were no records remaining." }
            return
        }
        // we now have the alternative/exp scores for each response for each replication
        // a MODA model can now be built for each replication
        val modaMapByRep = mutableMapOf<Int, AdditiveMODAModel>()
        val mcbListData = mutableMapOf<String, MutableList<Double>>()
        for ((rep, altData) in scoresByRep) {
            val moda = AdditiveMODAModel(metricDefinitions, weights, name = "MODA Rep $rep")
            // convert altData to scores here
            moda.defineAlternatives(convertToScores(responseMetrics, altData), allowRescalingByMetrics = false)
            modaMapByRep[rep] = moda
            // capture overall average scores for MCB analysis of overall score
            val repObjValues = moda.multiObjectiveValuesByAlternative()
            for ((altName, objValue) in repObjValues) {
                if (!mcbListData.containsKey(altName)) {
                    mcbListData[altName] = mutableListOf()
                }
                mcbListData[altName]!!.add(objValue)
            }
        }
        myMODAByRepMap = modaMapByRep
        myMCBObjValMap = mcbListData
    }

    /**
     *  Returns a multiple comparison analyzer instance that permits
     *  the comparison of overall value for each alternative based on the MODA results.
     *  The returned result may be null if insufficient data exists to perform
     *  the analysis. There must be at least 2 alternative and there must be 2 or more
     *  observations for each alternative. The number of observations per alternative must
     *  also be the same.
     */
    fun mcbForOverallValue(): MultipleComparisonAnalyzer? {
        if (myMCBObjValMap.size < 2) {
            return null
        }
        val dm = myMCBObjValMap.mapValues { it.value.toDoubleArray() }.toMap()
        if (!MultipleComparisonAnalyzer.checkLengths(dm)) {
            return null
        }
        val size = dm.values.first().size // all have the same size
        if (size < 2) {
            return null
        }
        return MultipleComparisonAnalyzer(dm, "MODA Overall Value")
    }

    /**
     *  Returns a map holding multiple comparison results for each response.
     *  The response values represent the values from the value function transformation.
     *  Thus, the MCB comparison is done on the value domains.
     *
     *  The key to the returned map is the response name. The associated
     *  multiple comparison analyzer represents the comparison for that response
     *  across all the experiments/alternatives.  If insufficient data is
     *  available, then the response is not included.
     */
    fun mcbForResponseMODAValues(): Map<String, MultipleComparisonAnalyzer> {
        // the key is the response name
        val map = mutableMapOf<String, MultipleComparisonAnalyzer>()
        // mcb holds dataMap: Map<String, DoubleArray> where keys are experiment names
        // and arrays are replication data for a specific response
        // go through the responses and make an MCA for each one
        // outer key is alternative, so we get the value function value for the specific metric
        val eMap = replicatedResponseMODAValues()
        for (responseName in responseNames) {
            val dMap = mutableMapOf<String, DoubleArray>()
            for ((eName, rMap) in eMap) {
                val data = rMap[responseName]!!
                if (data.size >= 2) {
                    dMap[eName] = rMap[responseName]!!.toDoubleArray()
                }
            }
            val mcb = MultipleComparisonAnalyzer(dMap, responseName = responseName)
            mcb.label = responseName
            map[responseName] = mcb
        }
        return map
    }

    /**
     *  Extracts the response performance as MODA values (i.e. after value function processing)
     *  The returned map of maps has the outer key as the experiment/alternative name.
     *  The associated inner map holds the response values for each replication by response name (key).
     */
    fun replicatedResponseMODAValues(): Map<String, Map<String, List<Double>>> {
        // outer key = experiment name/alternative, inner key is response name, array is across replication data
        val map = mutableMapOf<String, MutableMap<String, MutableList<Double>>>()
        for ((_, moda) in myMODAByRepMap) {
            // get the response MODA values for this replication
            val altMap = moda.alternativeValuesByMetric()
            for ((eName, mMap) in altMap) {
                if (!map.containsKey(eName)) {
                    map[eName] = mutableMapOf()
                }
                // get the map
                val rMap = map[eName]!!
                for ((metric, value) in mMap) {
                    if (!rMap.containsKey(metric.name)) {
                        rMap[metric.name] = mutableListOf()
                    }
                    rMap[metric.name]!!.add(value)
                }
            }
        }
        return map
    }

    /**
     *  Computes and returns the raw replication values for the responses for
     *  each experiment/alternative. The returned map of maps has
     *  an outer key of the experiment/alternative name. The inner map
     *  has keys representing the named responses. The associated array
     *  contains the associated replication values of the response variable (within
     *  replication average, or ending counter value), a value for each replication.
     */
    fun replicationPerformance(): Map<String, Map<String, DoubleArray>> {
        val map = mutableMapOf<String, Map<String, DoubleArray>>()
        val r1 = myResponseData.groupBy { it.exp_name }
        for ((eName, dList) in r1) {
            val g1 = dList.groupBy { it.stat_name }
            val g2 = g1.mapValues { entry -> entry.value.map { it.rep_value ?: Double.NaN } }
            val g3 = g2.mapValues { it.value.toDoubleArray() }
            map[eName] = g3
        }
        return map
    }

    /**
     *  Computes the average performance for each alternative for each response
     */
    fun averagePerformance(): Map<String, Map<String, Double>> {
        val map = mutableMapOf<String, Map<String, Double>>()
        val r1 = myResponseData.groupBy { it.exp_name }
        for ((k, v) in r1) {
            val g1 = v.groupBy { it.stat_name }
            val g2 = g1.mapValues { entry -> entry.value.map { it.rep_value ?: Double.NaN } }
            val g3 = g2.mapValues { it.value.average() }
            map[k] = g3
        }
        return map
    }

    /**
     *  Returns a map holding multiple comparison results for each response.
     *  The key to the returned map is the response name. The associated
     *  multiple comparison analyzer represents the comparison for that response
     *  across all the experiments/alternatives.  If insufficient data is
     *  available, then the response is not included.
     */
    fun mcbForResponsePerformance(): Map<String, MultipleComparisonAnalyzer> {
        // the key is the response name
        val map = mutableMapOf<String, MultipleComparisonAnalyzer>()
        // mcb holds dataMap: Map<String, DoubleArray> where keys are experiment names
        // and arrays are replication data for a specific response
        val eMap = replicationPerformance()
        for (responseName in responseNames) {
            val dMap = mutableMapOf<String, DoubleArray>()
            for ((eName, rMap) in eMap) {
                val data = rMap[responseName]!!
                if (data.size >= 2) {
                    dMap[eName] = rMap[responseName]!!
                }
            }
            val mcb = MultipleComparisonAnalyzer(dMap, responseName = responseName)
            mcb.label = responseName
            map[responseName] = mcb
        }
        return map
    }

    /**
     *  Returns a MODA model based on the average performance of the responses across
     *  the replications.
     */
    fun averageMODA(): AdditiveMODAModel {
        val moda = AdditiveMODAModel(metricDefinitions, weights, name = "Average MODA")
        val ap = averagePerformance()
        // convert altData to scores here
        moda.defineAlternatives(convertToScores(responseMetrics, ap), allowRescalingByMetrics = false)
        return moda
    }

    /**
     *  Converts the un-scored values to scored values. The [unScoredValues]
     *  map contains the outer key = experiment name, inner key response
     *  name with its value
     */
    private fun convertToScores(
        responseMetrics: Map<String, MetricIfc>,
        unScoredValues: Map<String, Map<String, Double>>
    ): Map<String, List<Score>> {
        val map = mutableMapOf<String, MutableList<Score>>()
        // key is exp/alt, list holds scores of each response
        for ((expName, responseMap) in unScoredValues) {
            if (!map.containsKey(expName)) {
                map[expName] = mutableListOf()
            }
            // get the list
            val scoreList = map[expName]!! // must be there, now we can add scores
            for ((responseName, value) in responseMap) {
                // look up the metric for the response
                val m = responseMetrics[responseName]!!
                // use the metric to create the score; a missing or non-finite value is the worst score
                val s = if (!value.isFinite()) m.badScore() else Score(m, value)
                scoreList.add(s)
            }
        }
        return map
    }

    /**
     *  Processes the within replication view data from a set of experiments. Reorganizes the data
     *  and returns for each replication, the experiment, and the responses and their values for the
     *  replication.  The returned Map<Int, Map<String, Map<String, Double>>>
     *  (key Int = replication number, key exp name, key response name, response value
     *
     */
    private fun processWithinRepViewData(): Map<Int, Map<String, Map<String, Double>>> {
        // get the data by replication
        val byRep = myResponseData.groupBy { it.rep_id }
        val performanceByRep = mutableMapOf<Int, MutableMap<String, Map<String, Double>>>()
        for ((rep, data) in byRep) {
            // get the data for each experiment
            val byExp = data.groupBy { it.exp_name }
            // now process each experiment
            val responsesByExperiment = mutableMapOf<String, Map<String, Double>>()
            for ((eName, byExpData) in byExp) {
                // get each response's data value for the replication into a list
                val responseMap = mutableMapOf<String, Double>() // name of response, value of response
                for (vData in byExpData) {
                    responseMap[vData.stat_name] = vData.rep_value ?: Double.NaN
                }
                responsesByExperiment[eName] = responseMap
            }
            // we now have the alternative/exp score for each response for the current replication
            performanceByRep[rep] = responsesByExperiment
        }
        return performanceByRep
    }

    override fun toString(): String {
        return asString()
    }

    /**
     *  Constructs a string representation of the results.
     *
     *  @param includeMCBByResponse If true, the output includes an MCB analysis of each
     *  response variable. The default is true.
     *  @param includeOverallRankFreq If true, the output includes the overall rank frequencies
     *  across the alternative. The default is false.
     *  @param includeMCBByMODAResponse If true the output includes an MCB analysis of
     *  each response variable in terms of MODA value. The default is false.
     *  @param includeMODAByReplication If true, the output includes the MODA results
     *  for each replication. The default is false.
     */
    fun asString(
        includeMCBByResponse: Boolean = true,
        includeOverallRankFreq: Boolean = false,
        includeMCBByMODAResponse: Boolean = false,
        includeMODAByReplication: Boolean = false
    ): String {
        val sb = StringBuilder().apply {
            appendLine("Multi-Objective Analysis")
            appendLine("Alternatives:")
            for (alternative in alternativeNames) {
                appendLine("\t $alternative")
            }
            appendLine("Responses:")
            for (response in responseNames) {
                appendLine("\t $response")
            }
            appendLine()
            appendLine("Across Replication Analysis:")
            appendLine(averageMODA().toString())
            appendLine("MCB Analysis For Overall Value:")
            appendLine(mcbForOverallValue().toString())
            appendLine("-------------------------------------------")
            if (includeOverallRankFreq) {
                appendLine("Rank Frequencies Based on Overall Value")
                val freqMap = overallRankFrequenciesByAlternative()
                for ((alternative, freq) in freqMap) {
                    appendLine("Rank Frequencies for $alternative")
                    appendLine(freq.toDataFrame())
                }
            }
            appendLine("-------------------------------------------")
            if (includeMCBByResponse) {
                appendLine("MCB Analysis By Response")
                appendLine("-------------------------------------------")
                val mcbMap = mcbForResponsePerformance()
                for ((_, mcb) in mcbMap) {
                    appendLine(mcb.toString())
                }
                appendLine("-------------------------------------------")
            }
            if (includeMCBByMODAResponse) {
                appendLine("MCB Analysis By MODA Response")
                appendLine("-------------------------------------------")
                val mcbMap = mcbForResponseMODAValues()
                for ((_, mcb) in mcbMap) {
                    appendLine(mcb.toString())
                }
                appendLine("-------------------------------------------")
            }
            if (includeMODAByReplication) {
                for ((r, moda) in myMODAByRepMap) {
                    appendLine("MODA Results for Replication $r")
                    appendLine(moda.toString())
                }
                appendLine("-------------------------------------------")
            }
        }
        return sb.toString()
    }

    /**
     *  Tabulate the rank frequencies for each alternative based on overall MODA value
     */
    fun overallRankFrequenciesByAlternative(): Map<String, IntegerFrequency> {
        val map = mutableMapOf<String, IntegerFrequency>()
        for (alternative in alternativeNames) {
            map[alternative] = IntegerFrequency(name = "$alternative:Overall Rank")
        }
        for ((_, moda) in myMODAByRepMap) {
            val rankMap = moda.alternativeRankedByMultiObjectiveValue()
            for ((alternative, rank) in rankMap) {
                map[alternative]!!.collect(rank)
            }
        }
        return map
    }

    /**
     *  Prints the basic asString() results to the console.
     *
     *  @param includeMCBByResponse If true, the output includes an MCB analysis of each
     *  response variable. The default is true.
     *  @param includeOverallRankFreq If true, the output includes the overall rank frequencies
     *  across the alternative. The default is false.
     *  @param includeMCBByMODAResponse If true the output includes an MCB analysis of
     *  each response variable in terms of MODA value. The default is false.
     *  @param includeMODAByReplication If true, the output includes the MODA results
     *  for each replication. The default is false.
     */
    fun print(
        includeMCBByResponse: Boolean = true,
        includeOverallRankFreq: Boolean = false,
        includeMCBByMODAResponse: Boolean = false,
        includeMODAByReplication: Boolean = false
    ) {
        write(
            PrintWriter(System.out), includeMCBByResponse, includeOverallRankFreq,
            includeMCBByMODAResponse, includeMODAByReplication
        )
    }

    /**
     *  Writes the basic asString() results to the PrintWriter.
     *
     *  @param includeMCBByResponse If true, the output includes an MCB analysis of each
     *  response variable. The default is true.
     *  @param includeOverallRankFreq If true, the output includes the overall rank frequencies
     *  across the alternative. The default is true.
     *  @param includeMCBByMODAResponse If true the output includes an MCB analysis of
     *  each response variable in terms of MODA value. The default is true.
     *  @param includeMODAByReplication If true, the output includes the MODA results
     *  for each replication. The default is true.
     */
    fun write(
        out: PrintWriter,
        includeMCBByResponse: Boolean = true,
        includeOverallRankFreq: Boolean = true,
        includeMCBByMODAResponse: Boolean = true,
        includeMODAByReplication: Boolean = true
    ) {
        out.print(
            asString(
                includeMCBByResponse, includeOverallRankFreq,
                includeMCBByMODAResponse, includeMODAByReplication
            )
        )
        out.flush()
    }

    /**
     *  Writes the basic asString() results to a file within the KSL output directory.
     *
     *  @param includeMCBByResponse If true, the output includes an MCB analysis of each
     *  response variable. The default is true.
     *  @param includeOverallRankFreq If true, the output includes the overall rank frequencies
     *  across the alternative. The default is true.
     *  @param includeMCBByMODAResponse If true the output includes an MCB analysis of
     *  each response variable in terms of MODA value. The default is true.
     *  @param includeMODAByReplication If true, the output includes the MODA results
     *  for each replication. The default is true.
     */
    fun write(
        fileName: String,
        includeMCBByResponse: Boolean = true,
        includeOverallRankFreq: Boolean = true,
        includeMCBByMODAResponse: Boolean = true,
        includeMODAByReplication: Boolean = true
    ) {
        write(
            KSL.createPrintWriter(fileName), includeMCBByResponse, includeOverallRankFreq,
            includeMCBByMODAResponse, includeMODAByReplication
        )
    }

    /**
     *  Returns the results as a database holding MCBResultData, MCBIntervalData,
     *  MCBScreeningIntervalData, StatisticDataDb, and ObservationDataDb
     *  tables (tblMCBResults, tblStatistic, tblMCBIntervals,tblMCBScreeningIntervals, tblObservations).
     *  @param dbName the name of the database on the disk
     *  @param dir the directory to hold the database on the disk
     */
    fun resultsAsDatabase(
        dbName: String,
        dir: Path = KSL.dbDir,
        deleteIfExists: Boolean = true,
//        confidenceLevel: Double = defaultLevel,
//        delta: Double = defaultIndifferenceZone,
//        probCS: Double = defaultLevel,
//        context: String? = this.name,
//        subject: String? = null
    ): DatabaseIfc {
        val db = Database.createSimpleDb(resultTables(), dbName, dir, deleteIfExists)
        fillResultsDatabase(db)
        return db
    }

    /**
     *  Returns the results as an H2 database in memory, holding the same tables as [resultsAsDatabase].
     *  The database lives until its `close()`; its `saveToFile` keeps it in an H2 file.
     *  @param dbName the label of the database
     */
    fun resultsAsInMemoryDatabase(dbName: String): Database {
        val db = Database.createInMemorySimpleDb(resultTables(), dbName)
        try {
            fillResultsDatabase(db)
        } catch (e: RuntimeException) {
            db.close()
            throw e
        }
        return db
    }

    private fun resultTables(): Set<DbTableData> {
        val fr = FrequencyRecord()
        fr.tableName = "tblOverallRankFrequency"
        return setOf(
            MCBResultData(), MCBIntervalData(), MCBScreeningIntervalData(),
            StatisticDataDb(), ObservationDataDb(), ScoreData(), ValueData(),
            MetricData(), OverallValueData(), AlternativeRankFrequencyData(), fr
        )
    }

    private fun fillResultsDatabase(db: DatabaseIfc) {
        // save overall average moda to db
        saveMODADataToDb(db, averageMODA())
        // save overall value mcb to db
        val overallMCB = mcbForOverallValue()
        if (overallMCB != null) {
            saveMCBDataToDb(db, overallMCB, context = "Value Performance", subject = "Overall Value")
        } else {
            KSL.logger.info {"MODAAnalyzer: Overall Value MCB was null"}
        }
        // save mcb by response
        var mcbMap = mcbForResponsePerformance()
        for ((responseName, mcb) in mcbMap) {
            saveMCBDataToDb(db, mcb, context = "Raw Performance", subject = responseName)
        }
        // save the mcb responses for the moda values
        mcbMap = mcbForResponseMODAValues()
        for ((responseName, mcb) in mcbMap) {
            saveMCBDataToDb(db, mcb, context = "Value Performance", subject = responseName)
        }
        // save the moda results by replication
        for ((_, moda) in myMODAByRepMap) {
            saveMODADataToDb(db, moda)
        }
        // save overall rank frequencies??
        val freqMap = overallRankFrequenciesByAlternative()
        for ((_, freq) in freqMap) {
            val freqData = freq.frequencyData().map { it.asFrequencyRecord().apply { tableName = "tblOverallRankFrequency"  } }
            db.insertAllDbDataIntoTable(freqData, "tblOverallRankFrequency")
        }
    }

    private fun saveMODADataToDb(db: DatabaseIfc, moda: AdditiveMODAModel) {
        val metricData = moda.metricData()
        val scores = moda.alternativeScoreData()
        val values = moda.alternativeValueData()
        val overall = moda.alternativeOverallValueData()
        val ranks = moda.alternativeRankFrequencyData()
        db.insertAllDbDataIntoTable(metricData, "tblMetrics")
        db.insertAllDbDataIntoTable(scores, "tblScores")
        db.insertAllDbDataIntoTable(values, "tblValues")
        db.insertAllDbDataIntoTable(overall, "tblOverall")
        db.insertAllDbDataIntoTable(ranks, "tblRankFrequency")
    }

    private fun saveMCBDataToDb(
        db: DatabaseIfc,
        mcb: MultipleComparisonAnalyzer,
        context: String,
        subject: String,
        confidenceLevel: Double = mcb.defaultLevel,
        delta: Double = mcb.defaultIndifferenceZone,
        probCS: Double = mcb.defaultLevel
    ) {
        val mcbResults = mcb.mcbResultData(context, subject)
        val stats = mcb.statisticData(confidenceLevel, context, subject)
        val mcbIntervals = mcb.mcbIntervalData(delta, probCS, context, subject)
        val mcbScreening = mcb.mcbScreeningIntervalData(probCS, context, subject)
        val rawData = mcb.observationData(context = context, subject = subject)
        db.insertAllDbDataIntoTable(mcbResults, "tblMCBResults")
        db.insertAllDbDataIntoTable(stats, "tblStatistic")
        db.insertAllDbDataIntoTable(mcbIntervals, "tblMCBIntervals")
        db.insertAllDbDataIntoTable(mcbScreening, "tblMCBScreeningIntervals")
        db.insertAllDbDataIntoTable(rawData, "tblObservations")
    }

    companion object {

        /**
         *  Sums the weights. Can be used to process weights
         */
        fun sumWeights(weights: Map<String, Double>): Double {
            var sum = 0.0
            for ((_, weight) in weights) {
                sum = sum + weight
            }
            return sum
        }

        /**
         *  Provides recommended domain intervals for each response based on all observed simulated data
         *  across all experiments, by [recommendDomainInterval]. A response with no finite value is left out of the
         *  returned map, so that a caller can report it by name.
         */
        fun recommendMetricDomainIntervals(
            responseNames: Set<String>,
            responseData: List<WithinRepViewData>
        ): Map<String, Interval> {
            val map = mutableMapOf<String, Interval>()
            for (responseName in responseNames) {
                val data = valuesOf(responseName, responseData)
                if (canRecommendDomainInterval(data)) map[responseName] = recommendDomainInterval(data)
            }
            return map
        }

        /**
         *  Determines a range (interval of values) that likely bound the supplied
         *  data. This function can be useful for providing a domain for metrics
         *  for a scaling process.
         *
         *  The rule is the one [MODAModel] uses to fit a metric's domain. Non-finite values are left out. When all
         *  the values tie (their spread is at most [MODAModel.tiedScoreRelativeTolerance] times their largest
         *  magnitude), the interval is centred on the common value with half-width [MODAModel.tiedScoreHalfWidth],
         *  or that value's magnitude times the tolerance if larger. Otherwise it is the realized range widened at
         *  each end by the smaller of 1/(n - 1) and [MODAModel.maximumDomainMarginFraction] of its spread, for n
         *  finite values. The ends are not rounded, so the interval keeps the data's own scale.
         *
         *  @throws IllegalArgumentException if the data has no finite value; see [canRecommendDomainInterval]
         */
        fun recommendDomainInterval(data: DoubleArray): Interval {
            val recommendation = recommendDomain(data)
            require(recommendation != null) { "A domain cannot be recommended from data with no finite value" }
            return recommendation.interval
        }

        /**
         *  Determines a range (interval of values) that likely bound the supplied
         *  data, as the [DoubleArray] overload does.
         *
         *  @throws IllegalArgumentException if the data has no finite value; see [canRecommendDomainInterval]
         */
        fun recommendDomainInterval(data: Collection<Double>): Interval {
            return recommendDomainInterval(data.toDoubleArray())
        }

        /** Whether [recommendDomainInterval] can recommend a domain from [data]: true when it has a finite value. */
        fun canRecommendDomainInterval(data: DoubleArray): Boolean = data.any { it.isFinite() }

        /** Whether [recommendDomainInterval] can recommend a domain from [data]: true when it has a finite value. */
        fun canRecommendDomainInterval(data: Collection<Double>): Boolean = data.any { it.isFinite() }

        /**
         *  Whether [declared], with its open limits (infinite, or plus or minus [Double.MAX_VALUE]) filled from
         *  [data] by [recommendDomainInterval], holds every finite value of [data], as the analyzer requires of
         *  each response. Gives the reason in words when it does not: the data has no finite value to fill an open
         *  limit from, or a value lies beyond a declared limit, naming the first such value and the limit. Gives
         *  null when the domain can be completed and holds every finite value.
         */
        fun domainProblem(declared: Interval, data: Collection<Double>): String? {
            val lowerOpen = isOpenLimit(declared.lowerLimit)
            val upperOpen = isOpenLimit(declared.upperLimit)
            if ((lowerOpen || upperOpen) && !canRecommendDomainInterval(data)) {
                return "the data has no finite value to fill the domain's open limit from"
            }
            for (v in data) {
                if (!v.isFinite()) continue
                if (!lowerOpen && v < declared.lowerLimit) {
                    return "the value $v is below the declared lower limit ${declared.lowerLimit}; declare the response's domain to hold its data"
                }
                if (!upperOpen && v > declared.upperLimit) {
                    return "the value $v is above the declared upper limit ${declared.upperLimit}; declare the response's domain to hold its data"
                }
            }
            return null
        }

        /**
         *  The responses of [responseDefinitions] that the analyzer built from these arguments would refuse, each
         *  with its reason from [domainProblem], judged on the data the analyzer would score: [responseData]
         *  restricted to [alternativeNames], the defined responses, and the smallest replication count among the
         *  data. Empty when the analyzer can be built.
         */
        fun domainProblems(
            alternativeNames: Set<String>,
            responseDefinitions: Set<MODAAnalyzerData>,
            responseData: List<WithinRepViewData>
        ): Map<String, String> {
            val names = responseDefinitions.map { it.responseName }.toSet()
            return domainProblemsOf(responseDefinitions, filterWithinRepViewData(alternativeNames, names, responseData))
        }

        private fun domainProblemsOf(
            responseDefinitions: Set<MODAAnalyzerData>,
            scoredData: List<WithinRepViewData>
        ): Map<String, String> {
            val problems = linkedMapOf<String, String>()
            for (definition in responseDefinitions) {
                val problem = domainProblem(definition.domain, valuesOf(definition.responseName, scoredData))
                if (problem != null) problems[definition.responseName] = problem
            }
            return problems
        }

        private fun isOpenLimit(limit: Double): Boolean =
            limit.isInfinite() || limit == Double.MAX_VALUE || limit == -Double.MAX_VALUE

        /** [declared] with its open limits filled from [data], or null when [domainProblem] gives a reason. */
        private fun completeDomain(declared: Interval, data: List<Double>): Interval? {
            if (domainProblem(declared, data) != null) return null
            val lowerOpen = isOpenLimit(declared.lowerLimit)
            val upperOpen = isOpenLimit(declared.upperLimit)
            if (!lowerOpen && !upperOpen) return declared.instance()
            val recommended = recommendDomainInterval(data)
            val lower = if (lowerOpen) recommended.lowerLimit else declared.lowerLimit
            val upper = if (upperOpen) recommended.upperLimit else declared.upperLimit
            return Interval(lower, upper)
        }

        private fun valuesOf(responseName: String, data: List<WithinRepViewData>): List<Double> =
            data.filter { it.stat_name == responseName }.map { it.rep_value ?: Double.NaN }

        /**
         *  Filters the within replication view data to only the required experiments and responses, and trims
         *  every experiment to its first n replications (smallest replication numbers first), where n is the
         *  fewest replications among the study's experiments and must be 2 or more. Every alternative is scored
         *  on the same number of replications, and replications with the same number stay paired. Records of
         *  other experiments or responses do not affect the result.
         */
        private fun filterWithinRepViewData(
            alternativeNames: Set<String>,
            responseNames: Set<String>,
            responseData: List<WithinRepViewData>
        ): List<WithinRepViewData> {
            if (responseData.isEmpty()) {
                KSL.logger.info { "MODAAnalyzer: the supplied list of within replication view data was empty." }
                return emptyList()
            }
            // the study's own records: its experiments and responses, whatever else was supplied
            val studyData = responseData.filter { (it.exp_name in alternativeNames) && (it.stat_name in responseNames) }
            if (studyData.isEmpty()) {
                KSL.logger.info { "MODAAnalyzer: no within replication view records matched the experiment names and response names." }
                return emptyList()
            }
            // the replication numbers of each experiment, smallest first
            val repIdsByExp = studyData.groupBy { it.exp_name }
                .mapValues { (_, records) -> records.map { it.rep_id }.distinct().sorted() }
            // the fewest replications among the study's experiments
            val n = repIdsByExp.values.minOf { it.size }
            if (n <= 1) {
                KSL.logger.info { "MODAAnalyzer: There was only 1 replication in the within replication view data" }
                return emptyList()
            }
            val trimmed = repIdsByExp.filterValues { it.size > n }.keys
            if (trimmed.isNotEmpty()) {
                KSL.logger.info { "MODAAnalyzer: scoring each alternative on its first $n replications; trimmed: ${trimmed.sorted()}" }
            }
            val kept = repIdsByExp.mapValues { (_, ids) -> ids.take(n).toSet() }
            return studyData.filter { it.rep_id in kept.getValue(it.exp_name) }
        }
    }

}